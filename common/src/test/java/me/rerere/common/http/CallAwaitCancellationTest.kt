package me.rerere.common.http

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket
import java.util.concurrent.TimeUnit

/**
 * [await] is what the TTS providers use instead of the blocking `execute()`. Its contract is
 * that cancelling the coroutine also cancels the underlying OkHttp call — without it, a stopped
 * playback keeps a socket and a dispatcher thread for the whole read timeout.
 *
 * The test hangs a call against a listening socket that never answers, then cancels it.
 */
class CallAwaitCancellationTest {

    @Test
    fun `cancelling the coroutine cancels the underlying call`() = runBlocking {
        ServerSocket(0).use { server ->
            val client = OkHttpClient.Builder()
                .readTimeout(5, TimeUnit.MINUTES)
                .build()
            val call = client.newCall(
                Request.Builder()
                    .url("http://127.0.0.1:${server.localPort}/never-answers")
                    .build(),
            )

            val job = launch(Dispatchers.IO) {
                runCatching { call.await() }
            }
            delay(500)
            job.cancelAndJoin()

            assertTrue("cancelling the coroutine must cancel the OkHttp call", call.isCanceled())
        }
    }
}
