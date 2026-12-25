package me.rerere.myagent.ui.hooks

import android.content.Context
import android.util.Log
import android.widget.Toast
import androidx.compose.runtime.Composable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import me.rerere.tts.model.PlaybackState
import me.rerere.myagent.data.datastore.SettingsStore
import me.rerere.myagent.data.datastore.getSelectedTTSProvider
import me.rerere.myagent.utils.stripMarkdown
import me.rerere.tts.model.TTSResponse
import me.rerere.tts.provider.TTSManager
import me.rerere.tts.provider.TTSProviderSetting
import me.rerere.tts.controller.TtsController
import org.koin.compose.koinInject
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

private const val TAG = "TTS"

/**
 * Composable function to remember and manage custom TTS state.
 * Uses user-configured TTS providers instead of system TTS.
 */
/**
 * The TTS state is a process-wide singleton (see the Koin registration of [CustomTtsState]).
 *
 * It used to be created per composition, which meant the chat screen and the quick-chat overlay
 * each owned a [me.rerere.tts.controller.TtsController] with its own ExoPlayer: reading a reply
 * aloud in one surface kept playing underneath the other. The singleton also keeps the configured
 * provider and speed in sync from settings changes, which the old composable did via
 * DisposableEffect.
 */
@Composable
fun rememberCustomTtsState(): CustomTtsState = koinInject()

/**
 * Interface defining the public API of our custom TTS state holder.
 */
interface CustomTtsState {
    /** Flow indicating if the TTS provider is available and ready. */
    val isAvailable: StateFlow<Boolean>

    /** Flow indicating if the TTS is currently speaking. */
    val isSpeaking: StateFlow<Boolean>

    /** Flow holding any error message. */
    val error: StateFlow<String?>

    /** Flow indicating current chunk being processed (index) */
    val currentChunk: StateFlow<Int>

    /** Flow indicating total chunks in queue */
    val totalChunks: StateFlow<Int>

    /** Unified playback state (status, position, duration, speed, etc.) */
    val playbackState: StateFlow<PlaybackState>

    /**
     * Speaks the given text using the selected TTS provider.
     * Long texts will be automatically chunked and queued.
     */
    fun speak(text: String, flushCalled: Boolean = true)

    /**
     * 开始流式朗读会话：之后每句 [appendStream] 依次排队，句间空档不会让播放状态抖动。
     * @param flush true 丢弃上一轮未播完的内容；false 直接接在后面。
     */
    fun beginStream(flush: Boolean = false)

    /** 追加一句到流式会话，不打断正在播放的句子。 */
    fun appendStream(text: String)

    /** 结束流式会话，队列播完后自动收尾。 */
    fun endStream()

    /** Stops the current speech and clears the queue. */
    fun stop()

    /** Pauses the current playback. */
    fun pause()

    /** Resumes the paused playback. */
    fun resume()

    /** Skips to the next chunk in the queue. */
    fun skipNext()

    /** Fast forward current playback by [ms]. */
    fun fastForward(ms: Long = 5_000)

    /** Set playback [speed]. */
    fun setSpeed(speed: Float)

    /** Cleanup resources. */
    fun cleanup()
}

/**
 * Internal implementation of CustomTtsState.
 */
internal class CustomTtsStateImpl(
    private val context: Context,
    private val settingsStore: SettingsStore
) : CustomTtsState, KoinComponent {

    private val ttsManager by inject<TTSManager>()
    private val controller by lazy { me.rerere.tts.controller.TtsController(context, ttsManager) }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    init {
        // No screen owns this instance any more, so follow the settings here: swap the provider
        // only when it actually changed (setProvider(null) stops playback, and settings change for
        // unrelated reasons all the time) and keep the playback speed current.
        scope.launch {
            var lastProviderId: String? = null
            settingsStore.settingsFlow.collect { settings ->
                val provider = settings.getSelectedTTSProvider()
                val id = provider?.id?.toString()
                if (id != lastProviderId) {
                    lastProviderId = id
                    controller.setProvider(provider)
                }
                controller.setSpeed(settings.defaultTTSPlaybackSpeed)
            }
        }
    }

    override val isAvailable: StateFlow<Boolean> get() = controller.isAvailable
    override val isSpeaking: StateFlow<Boolean> get() = controller.isSpeaking
    override val error: StateFlow<String?> get() = controller.error
    override val currentChunk: StateFlow<Int> get() = controller.currentChunk
    override val totalChunks: StateFlow<Int> get() = controller.totalChunks
    override val playbackState: StateFlow<PlaybackState> get() = controller.playbackState

    fun updateProvider(provider: TTSProviderSetting?) {
        controller.setProvider(provider)
    }

    override fun speak(text: String, flushCalled: Boolean) {
        val processed = text.stripMarkdown()
        controller.speak(processed, flushCalled)
    }

    override fun beginStream(flush: Boolean) {
        controller.beginStream(flush)
    }

    override fun appendStream(text: String) {
        val processed = text.stripMarkdown()
        if (processed.isNotBlank()) controller.appendStream(processed)
    }

    override fun endStream() {
        controller.endStream()
    }

    override fun stop() {
        controller.stop()
    }

    override fun pause() {
        controller.pause()
        Log.d("CustomTtsState", "TTS paused")
    }

    override fun resume() {
        controller.resume()
        Log.d("CustomTtsState", "TTS resumed")
    }

    override fun skipNext() {
        controller.skipNext()
    }

    override fun fastForward(ms: Long) {
        controller.fastForward(ms)
    }

    override fun setSpeed(speed: Float) {
        controller.setSpeed(speed)
    }

    override fun cleanup() {
        // Kept for callers that want to release the engine explicitly; the singleton is otherwise
        // torn down with the process.
        scope.cancel()
        controller.dispose()
    }
}
