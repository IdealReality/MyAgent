package me.rerere.myagent.service

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.myagent.api.IAgentApi
import me.rerere.myagent.data.ai.tools.HeadlessConversations
import me.rerere.myagent.data.datastore.SettingsStore
import me.rerere.myagent.data.datastore.getCurrentAssistant
import me.rerere.myagent.data.model.Conversation
import me.rerere.myagent.data.repository.ConversationRepository
import org.koin.android.ext.android.inject
import java.util.UUID
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicReference
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * 键盘（同签名的 CyIME）→ agent 的绑定服务。
 *
 * 走真正的 [ChatService] 会话，不是一次性 provider 调用：带助手人格、系统提示、记忆
 * 和完整工具面，回复就是这条会话里的助手消息。会话固定为一条「[键盘]」对话，
 * 在应用里看得见、能接着聊。
 *
 * 审批：键盘没有审批通道，所以只标 browser-headless（浏览器工具不弹窗），
 * 不自动批准会改东西的工具。碰到要审批的工具立即返回提示，让用户去应用里那条对话点同意。
 */
class AgentApiService : Service() {

    companion object {
        private const val TAG = "MyAgent-AgentApi"
        private const val API_VERSION = 2
        private const val TIMEOUT_MS = 95_000L
        private const val PREFS = "keyboard_agent"
        private const val KEY_CONV = "conversation_id"
    }

    private val chatService: ChatService by inject()
    private val conversationRepo: ConversationRepository by inject()
    private val settingsStore: SettingsStore by inject()

    /**
     * Binder calls arrive on arbitrary pool threads, so the handshake token and the
     * one-request-at-a-time contract cannot live in plain fields: a non-volatile `var` is
     * racy between `connect` / `ask` / `cancel` / `onUnbind`, and two concurrent `ask`s
     * would interleave two generations into the same conversation.
     *
     * The semaphore also bounds how many binder threads a slow turn can park — the pool is
     * 16 threads and each `ask` may block up to [TIMEOUT_MS], so unbounded calls could
     * starve every other binding into this process.
     */
    private val token = AtomicReference<String?>(null)
    private val inFlight = Semaphore(1)

    /** Only used for work that must outlive a binder call (cancel → stopGeneration). */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private inner class Api : IAgentApi.Stub() {
        override fun connect(): String? {
            val t = UUID.randomUUID().toString()
            token.set(t)
            Log.i(TAG, "keyboard connected")
            return t
        }

        override fun getApiVersion(): Int = API_VERSION

        override fun ask(token: String?, text: String?, mode: String?): String? {
            val expected = this@AgentApiService.token.get() ?: return null
            if (token != expected) return null
            if (text.isNullOrBlank()) return null
            if (!inFlight.tryAcquire()) {
                // A second request while the first is still streaming would run a second
                // generation against the same conversation; refuse instead of queueing.
                return "ERR: 上一条还在处理，等它返回再试。"
            }
            try {
                return runBlocking(Dispatchers.IO) {
                    withTimeoutOrNull(TIMEOUT_MS) {
                        runCatching { askViaChat(text, mode ?: "rewrite") }
                            .getOrElse { explain(it) }
                    } ?: "ERR: 超时（95 秒）。这条已经发到 MyAgent 的「[键盘]」对话里，打开看进度。"
                }
            } finally {
                inFlight.release()
            }
        }

        override fun cancel(token: String?): Boolean {
            // Compare-and-clear, never clear-then-restore: a concurrent connect() may have
            // installed a fresh token between the read and the restore, and writing the old
            // value back would have silently invalidated the new binding.
            val current = this@AgentApiService.token.get() ?: return false
            if (token != null && token != current) return false
            if (!this@AgentApiService.token.compareAndSet(current, null)) return false
            // Clearing the token alone left the generation running: the IME closed its
            // overlay, but the [键盘] conversation kept streaming (and billing) until it
            // finished on its own. Stop the turn too.
            scope.launch {
                runCatching {
                    chatService.stopGeneration(ensureConversation())
                }.onFailure { Log.w(TAG, "cancel: stopGeneration failed", it) }
            }
            return true
        }
    }

    private val api = Api()

    override fun onBind(intent: Intent?): IBinder? {
        Log.i(TAG, "bind uid=" + android.os.Process.myUid())
        return api
    }

    override fun onUnbind(intent: Intent?): Boolean {
        token.set(null)
        // 输入法解绑 = 没有任何「无界面调用」在跑了：把这条键盘会话的 headless 标记解除。
        // 兜住 cancel/超时后消息还排在队列里、reply 永不完成的那条路径，否则标记会一直留着，
        // 让用户在应用里打开这条对话时也走 headless 的浏览器池。
        clearKeyboardHeadlessMark()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        clearKeyboardHeadlessMark()
        scope.cancel()
        super.onDestroy()
    }

    /** 解除当前键盘会话的 browser-headless 标记（没有会话或解析失败时什么都不做）。 */
    @OptIn(ExperimentalUuidApi::class)
    private fun clearKeyboardHeadlessMark() {
        val saved = getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_CONV, null)
            ?.let { runCatching { Uuid.parse(it) }.getOrNull() }
            ?: return
        HeadlessConversations.unmark(saved)
    }

    @OptIn(ExperimentalUuidApi::class)
    private suspend fun ensureConversation(): Uuid {
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        val saved = prefs.getString(KEY_CONV, null)?.let { runCatching { Uuid.parse(it) }.getOrNull() }
        if (saved != null && conversationRepo.existsConversationById(saved)) return saved

        val assistantId = settingsStore.settingsFlow.value.getCurrentAssistant().id
        val id = Uuid.random()
        val conversation = Conversation.ofId(
            id = id,
            assistantId = assistantId,
            newConversation = true,
        ).copy(title = "[键盘] 输入法里叫的助手")
        conversationRepo.insertConversation(conversation)
        // 这里**不**标 browser-headless：这条会话在应用里是可见、可以接着聊的普通对话。
        // 一次性永久标记会让它在应用内也永远走 headless 的浏览器池、并且绕过 fast-path
        // 路由——标记的语义是「这一次调用没有界面」，所以按每次 ask 包在 try/finally 里。
        prefs.edit().putString(KEY_CONV, id.toString()).apply()
        Log.i(TAG, "created keyboard conversation $id")
        return id
    }

    private suspend fun askViaChat(text: String, mode: String): String {
        val conversationId = ensureConversation()
        chatService.initializeConversation(conversationId)
        // 键盘没有审批通道，所以这一轮只标 browser-headless（浏览器工具不弹窗）。
        // 按 ask 标记、按这一轮的实际结束解除：
        //  - ask 超时（95 秒）时生成还在 ChatService 里跑，不能在 finally 里直接解除，
        //    否则那半轮会退回交互式浏览器；把解除挂到 reply 的完成回调上。
        //  - 什么都没挂上就抛异常时，finally 兜底解除，绝不泄漏成永久标记。
        HeadlessConversations.markBrowserHeadless(conversationId)
        var unmarkOnCompletion = false
        try {
            val deferred = chatService.enqueueVoiceMessage(conversationId, promptOf(text, mode))
            deferred.invokeOnCompletion { HeadlessConversations.unmark(conversationId) }
            unmarkOnCompletion = true
            val reply = deferred.await()
            return reply?.trim().orEmpty().ifBlank { "ERR: 没有生成内容" }
        } finally {
            if (!unmarkOnCompletion) HeadlessConversations.unmark(conversationId)
        }
    }

    private fun promptOf(text: String, mode: String): String = buildString {
        append("[来自输入法键盘] ")
        append(
            when (mode) {
                "reply" -> "后面是对方发来的消息，直接给 3 条能发出去的简短回复，每条一行，不要解释。"
                "rewrite" -> "把后面这段文字改写成通顺自然的版本（保持原意和语言），只输出结果。"
                "translate" -> "把后面这段文字翻译成自然的另一种语言（中文↔英文），只输出译文。"
                "summary" -> "用不超过三句话概括后面的文字，只输出摘要。"
                else -> "回答后面的请求，简洁直接。"
            }
        )
        append("\n\n")
        append(text.take(8000))
    }

    private fun explain(error: Throwable): String {
        val message = error.message.orEmpty()
        Log.w(TAG, "ask failed: " + error.javaClass.simpleName + " " + message)
        return when {
            message.contains("tool", true) || message.contains("approval", true) || message.contains("工具") ->
                "ERR: 这轮要用到需要你批准的工具。打开 MyAgent 里「[键盘] 输入法里叫的助手」那条对话，点同意后就能继续。"
            else -> "ERR: " + (message.ifBlank { error.javaClass.simpleName })
        }
    }
}
