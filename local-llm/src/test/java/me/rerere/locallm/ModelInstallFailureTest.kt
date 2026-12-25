package me.rerere.locallm

import java.io.File
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 下载的失败通道必须是事件，不能是异常。
 *
 * 2026-11-19 真机崩溃：OkHttp 的连接超时是**直接抛**的，不会走 `Progress.Failed`；
 * 它从 viewModelScope 冒到主线程，把进程带走（`SocketTimeoutException` + `StandaloneCoroutine`）。
 * 这条用例指向一个必然连不上的地址，断言 flow 正常结束并发出 `Failed`。
 */
class ModelInstallFailureTest {

    @Test
    fun `an unreachable host becomes a Failed event instead of throwing`() = runBlocking {
        val target = File.createTempFile("unreachable", ".gguf").apply { deleteOnExit() }
        val events = mutableListOf<ModelInstall.Progress>()

        ModelInstall.download(
            client = OkHttpClient(),
            url = "http://127.0.0.1:1/model.gguf",
            target = target,
            mirrorEnabled = false,
            maxAttempts = 2,
            retryDelayMillis = { 0L },
        ).collect { events += it }

        assertTrue("至少要有一个事件", events.isNotEmpty())
        assertTrue(
            "最后一个事件必须是 Failed，实际是 ${events.last()}",
            events.last() is ModelInstall.Progress.Failed,
        )
    }
}
