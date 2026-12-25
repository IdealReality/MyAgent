package me.rerere.myagent.data.keyboard

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.util.Log
import com.cyletix.cyime.api.IMaintenance
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 键盘自维护客户端：绑定 CyIME 的 MaintenanceService（同签名才 bind 得上），
 * 提供查状态 / 读写 Rime 配置 / 重新部署 / 读日志。每次调用自建链路，用完解绑。
 */
class MaintenanceClient(private val context: Context) {

    companion object {
        private const val TAG = "MyAgent-CyimeMaintain"
        const val KEYBOARD_PACKAGE = "com.cyletix.cyime"
        const val SERVICE_CLASS = "com.kingzcheung.xime.keyboardapi.MaintenanceService"
        private const val BIND_TIMEOUT_MS = 8_000L
        private const val CALL_TIMEOUT_MS = 200_000L
    }

    private fun <T> withSession(block: (IMaintenance) -> T): T? = runCatching {
        val latch = CountDownLatch(1)
        val ref = AtomicReference<IMaintenance?>(null)
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                ref.set(IMaintenance.Stub.asInterface(service)); latch.countDown()
            }
            override fun onServiceDisconnected(name: ComponentName?) { ref.set(null) }
        }
        val intent = Intent().setComponent(ComponentName(KEYBOARD_PACKAGE, SERVICE_CLASS))
        val bound = runCatching {
            context.bindService(intent, conn, Context.BIND_AUTO_CREATE)
        }.getOrDefault(false)
        if (!bound) {
            Log.w(TAG, "bind refused (CyIME 未安装或签名不同)")
            return null
        }
        try {
            latch.await(BIND_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            val api = ref.get() ?: return null
            block(api)
        } finally {
            runCatching { context.unbindService(conn) }
        }
    }.getOrNull()

    private fun <T> call(block: (IMaintenance, String) -> T): T? = withSession { api ->
        val token = api.connect() ?: return@withSession null
        block(api, token)
    }

    /** JSON 文本：版本、rime 目录、内置资源 revision、被跳过的资源、custom 配置列表。 */
    suspend fun status(): String? = withContext(Dispatchers.IO) {
        withTimeoutOrNull(CALL_TIMEOUT_MS) { withSession { it.status() } }
    }

    suspend fun readConfig(rel: String): String? = withContext(Dispatchers.IO) {
        withTimeoutOrNull(CALL_TIMEOUT_MS) { call { api, token -> api.readConfig(token, rel) } }
    }

    suspend fun writeConfig(rel: String, content: String): Boolean = withContext(Dispatchers.IO) {
        withTimeoutOrNull(CALL_TIMEOUT_MS) { call { api, token -> api.writeConfig(token, rel, content) } } ?: false
    }

    suspend fun redeploy(): String? = withContext(Dispatchers.IO) {
        withTimeoutOrNull(CALL_TIMEOUT_MS) { call { api, token -> api.redeploy(token) } }
    }

    suspend fun recentLogs(maxLines: Int): String? = withContext(Dispatchers.IO) {
        withTimeoutOrNull(CALL_TIMEOUT_MS) { call { api, token -> api.recentLogs(token, maxLines) } }
    }
}
