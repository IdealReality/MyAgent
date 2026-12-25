package me.rerere.myagent.service

import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import me.rerere.myagent.CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID
import me.rerere.myagent.R
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "ChatGenerationFgs"

/**
 * Upper bound for one wake-lock **lease**. A missed release() used to hold the CPU forever, so
 * the lock is always time-boxed; the service renews the lease while work is still wanted (see
 * [WAKE_LOCK_RENEW_INTERVAL_MS]), so a cap can never cut a live run short. 15 minutes covers a
 * long tool-heavy turn, and any turn still running past it simply gets a fresh lease.
 */
internal const val WAKE_LOCK_TIMEOUT_MS = 15 * 60 * 1000L

/**
 * How often the lease is renewed while a generation is wanted. Must be comfortably shorter than
 * [WAKE_LOCK_TIMEOUT_MS]: with a 15-minute lease a 5-minute tick survives two missed renewals
 * (Doze coalescing the timer, a stalled main thread) before the CPU could sleep mid-turn.
 */
internal const val WAKE_LOCK_RENEW_INTERVAL_MS = 5 * 60 * 1000L

/**
 * Whether a renewal tick must re-acquire the wake lock: only while a run is still desired, and
 * only when the lease outlives the renewal interval (otherwise the lock would lapse between
 * ticks and the CPU could sleep mid-generation). Pure so the invariant is unit-tested without a
 * PowerManager.
 */
internal fun shouldRenewWakeLock(
    desiredRun: Boolean,
    leaseMs: Long = WAKE_LOCK_TIMEOUT_MS,
    intervalMs: Long = WAKE_LOCK_RENEW_INTERVAL_MS,
): Boolean = desiredRun && leaseMs > intervalMs

/**
 * Keeps an interactive generation alive after the UI is backgrounded. It owns no generation
 * state; [ChatService] starts it before a request begins and stops it after the final task ends.
 */
class ChatGenerationForegroundService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null
    private val renewalHandler by lazy { Handler(Looper.getMainLooper()) }
    private val renewWakeLock = object : Runnable {
        override fun run() {
            if (!shouldRenewWakeLock(shouldRun.get())) {
                // A stop raced this tick: the service is either tearing down or already stopped.
                releaseWakeLock()
                return
            }
            // Reference-counted(false): acquire() on a held lock re-arms its timeout, which is
            // exactly the renewal we want — no release/acquire gap where the CPU could sleep.
            acquireWakeLock()
            renewalHandler.postDelayed(this, WAKE_LOCK_RENEW_INTERVAL_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // A stop request can race a subsequent Send. The shared desired-state flag makes a
        // delayed stale stop a no-op instead of tearing down the foreground service for the
        // newer generation.
        if (!shouldRun.get()) {
            readiness.markUnavailable()
            cancelWakeLockRenewal()
            stopForeground(STOP_FOREGROUND_REMOVE)
            releaseWakeLock()
            stopSelfResult(startId)
            return START_NOT_STICKY
        }

        if (!startForegroundCompat()) {
            readiness.markUnavailable()
            cancelWakeLockRenewal()
            stopSelf(startId)
            return START_NOT_STICKY
        }
        acquireWakeLock()
        scheduleWakeLockRenewal()
        // Do not let ChatService open the streaming socket until both startForeground() and the
        // partial wake lock are active. Merely calling startForegroundService() does not provide
        // that ordering guarantee when the user presses Home immediately after Send.
        readiness.markReady()
        // An OEM may reclaim the service while the process remains alive. Sticky restart lets it
        // reacquire the foreground notification and wake lock while work is still requested.
        return START_STICKY
    }

    override fun onDestroy() {
        if (shouldRun.get()) readiness.markUnavailable()
        cancelWakeLockRenewal()
        releaseWakeLock()
        super.onDestroy()
    }

    private fun startForegroundCompat(): Boolean = try {
        val notificationBuilder = NotificationCompat.Builder(this, CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.small_icon)
            .setContentTitle(getString(R.string.notification_live_update_title))
            .setContentText(getString(R.string.app_name))
            .setContentIntent(buildLaunchPendingIntent())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            notificationBuilder.setRequestPromotedOngoing(true)
        }
        if (Build.VERSION.SDK_INT >= 36) {
            notificationBuilder.setShortCriticalText(
                getString(R.string.notification_live_update_chip_thinking)
            )
        }
        val notification = notificationBuilder.build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        true
    } catch (error: Exception) {
        // Generation keeps running on the app scope when an OEM rejects the FGS request. The
        // failure is logged because the device's battery policy can then still interrupt it.
        Log.w(TAG, "Unable to start chat-generation foreground service", error)
        false
    }

    private fun buildLaunchPendingIntent(): PendingIntent = PendingIntent.getActivity(
        this,
        0,
        packageManager.getLaunchIntentForPackage(packageName),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun acquireWakeLock() {
        val lock = wakeLock ?: getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "myagent:chat_generation")
            ?.also {
                it.setReferenceCounted(false)
                wakeLock = it
            }
            ?: return
        // Always acquire, even when held: with reference counting off, acquire() on a held lock
        // re-arms its timeout — that IS the renewal. Skipping it while held is what let a turn
        // longer than one lease silently lose the CPU.
        lock.acquire(WAKE_LOCK_TIMEOUT_MS)
    }

    private fun releaseWakeLock() {
        runCatching {
            wakeLock?.takeIf { it.isHeld }?.release()
        }.onFailure { Log.w(TAG, "Unable to release chat-generation wake lock", it) }
        wakeLock = null
    }

    /**
     * Arm the renewal tick. Called on every (re)start: the run can outlive one lease (a long
     * tool-heavy turn), and without renewal the CPU is allowed to sleep mid-stream after
     * [WAKE_LOCK_TIMEOUT_MS].
     */
    private fun scheduleWakeLockRenewal() {
        renewalHandler.removeCallbacks(renewWakeLock)
        renewalHandler.postDelayed(renewWakeLock, WAKE_LOCK_RENEW_INTERVAL_MS)
    }

    private fun cancelWakeLockRenewal() {
        renewalHandler.removeCallbacks(renewWakeLock)
    }

    companion object {
        private const val ACTION_RECONCILE = "me.rerere.myagent.action.RECONCILE_CHAT_GENERATION_FGS"
        private const val NOTIFICATION_ID = 2002
        private const val STARTUP_TIMEOUT_MS = 5_000L
        private val shouldRun = AtomicBoolean(false)
        private val readiness = ForegroundServiceReadiness()

        fun start(context: Context) {
            shouldRun.set(true)
            readiness.requestStart()
            runCatching {
                ContextCompat.startForegroundService(
                    context.applicationContext,
                    Intent(context, ChatGenerationForegroundService::class.java).apply {
                        action = ACTION_RECONCILE
                    },
                )
            }.onFailure {
                readiness.markUnavailable()
                Log.w(TAG, "Unable to request chat-generation foreground service", it)
            }
        }

        suspend fun awaitReady(): Boolean = readiness.awaitReady(STARTUP_TIMEOUT_MS)

        fun stop(context: Context) {
            shouldRun.set(false)
            readiness.requestStop()
            val serviceIntent = Intent(context, ChatGenerationForegroundService::class.java).apply {
                action = ACTION_RECONCILE
            }
            runCatching {
                // This delivers an ordered state reconciliation to an already-running FGS.
                // It avoids stopService() racing a new start and killing its service instance.
                context.applicationContext.startService(serviceIntent)
            }.recoverCatching {
                // If the platform refuses a normal background start, there is no active work
                // left according to the tracker, so a direct stop is safe as a last resort.
                context.applicationContext.stopService(serviceIntent)
            }.onFailure { Log.w(TAG, "Unable to stop chat-generation foreground service", it) }
        }
    }
}
