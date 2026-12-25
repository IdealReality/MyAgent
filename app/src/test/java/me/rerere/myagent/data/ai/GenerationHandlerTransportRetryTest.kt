package me.rerere.myagent.data.ai

import java.io.IOException
import kotlinx.coroutines.CancellationException
import me.rerere.ai.provider.providers.openai.ResponseStreamErrorException
import me.rerere.ai.util.HttpException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

class GenerationHandlerTransportRetryTest {
    @Test
    fun `does not report an empty stream once a chunk arrived, even without parseable parts`() {
        assertFalse(shouldReportEmptyGenerationStream(receivedAnyChunk = true))
    }

    @Test
    fun `still reports an empty stream when zero chunks arrived`() {
        assertTrue(shouldReportEmptyGenerationStream(receivedAnyChunk = false))
    }

    @Test
    fun `retries an abort before any model output`() {
        assertTrue(
            shouldRetryGenerationStreamFailure(
                failure = IOException("Software caused connection abort"),
                retryAttempt = 0,
                maxRetries = 2,
                receivedMeaningfulOutput = false,
            )
        )
    }

    @Test
    fun `does not replay a stream after meaningful output`() {
        assertFalse(
            shouldRetryGenerationStreamFailure(
                failure = IOException("connection reset"),
                retryAttempt = 0,
                maxRetries = 2,
                receivedMeaningfulOutput = true,
            )
        )
    }

    @Test
    fun `does not retry after the configured attempts`() {
        assertFalse(
            shouldRetryGenerationStreamFailure(
                failure = IOException("connection reset"),
                retryAttempt = 2,
                maxRetries = 2,
                receivedMeaningfulOutput = false,
            )
        )
    }

    @Test
    fun `retries non network failures`() {
        assertTrue(
            shouldRetryGenerationStreamFailure(
                failure = IllegalStateException("response body could not be decoded"),
                retryAttempt = 0,
                maxRetries = 5,
                receivedMeaningfulOutput = false,
            )
        )
    }

    @Test
    fun `does not retry user cancellation`() {
        assertFalse(
            shouldRetryGenerationStreamFailure(
                failure = CancellationException("Generation cancelled by user"),
                retryAttempt = 0,
                maxRetries = 5,
                receivedMeaningfulOutput = false,
            )
        )
    }

    @Test
    fun `does not retry a provider business error`() {
        assertFalse(
            shouldRetryGenerationStreamFailure(
                failure = ResponseStreamErrorException(
                    code = "context_length_exceeded",
                    message = "Response API response.failed [context_length_exceeded]: maximum context length",
                ),
                retryAttempt = 0,
                maxRetries = 10,
                receivedMeaningfulOutput = false,
            )
        )
    }

    @Test
    fun `does not retry deterministic 4xx client errors`() {
        for (statusCode in listOf(400, 401, 403, 404)) {
            assertFalse(
                "status $statusCode should not retry",
                shouldRetryGenerationStreamFailure(
                    failure = HttpException("client error", statusCode = statusCode),
                    retryAttempt = 0,
                    maxRetries = 5,
                    receivedMeaningfulOutput = false,
                )
            )
        }
    }

    @Test
    fun `retries the 4xx statuses that signal a transient condition`() {
        for (statusCode in listOf(408, 409, 425, 429)) {
            assertTrue(
                "status $statusCode should retry",
                shouldRetryGenerationStreamFailure(
                    failure = HttpException("transient client error", statusCode = statusCode),
                    retryAttempt = 0,
                    maxRetries = 5,
                    receivedMeaningfulOutput = false,
                )
            )
        }
    }

    @Test
    fun `retries 5xx server errors`() {
        for (statusCode in listOf(500, 503)) {
            assertTrue(
                "status $statusCode should retry",
                shouldRetryGenerationStreamFailure(
                    failure = HttpException("server error", statusCode = statusCode),
                    retryAttempt = 0,
                    maxRetries = 5,
                    receivedMeaningfulOutput = false,
                )
            )
        }
    }

    @Test
    fun `retries a failure with no status code attached`() {
        assertTrue(
            shouldRetryGenerationStreamFailure(
                failure = HttpException("no status known", statusCode = null),
                retryAttempt = 0,
                maxRetries = 5,
                receivedMeaningfulOutput = false,
            )
        )
    }

    @Test
    fun `a wrapped deterministic 4xx is still found through the cause chain`() {
        val wrapped = RuntimeException(
            "wrapper",
            HttpException("client error", statusCode = 400),
        )
        assertFalse(
            shouldRetryGenerationStreamFailure(
                failure = wrapped,
                retryAttempt = 0,
                maxRetries = 5,
                receivedMeaningfulOutput = false,
            )
        )
    }

    @Test
    fun `does not retry a 429 resource exhausted quota error`() {
        assertFalse(
            shouldRetryGenerationStreamFailure(
                failure = HttpException(
                    "RESOURCE_EXHAUSTED: Quota exceeded",
                    statusCode = 429,
                ),
                retryAttempt = 0,
                maxRetries = 5,
                receivedMeaningfulOutput = false,
            )
        )
    }

    @Test
    fun `does not retry a 429 whose cause chain reports resource has been exhausted`() {
        val wrapped = RuntimeException(
            "wrapper",
            HttpException("The resource has been exhausted", statusCode = 429),
        )
        assertFalse(
            shouldRetryGenerationStreamFailure(
                failure = wrapped,
                retryAttempt = 0,
                maxRetries = 5,
                receivedMeaningfulOutput = false,
            )
        )
    }

    @Test
    fun `still retries a plain 429 rate limit message`() {
        assertTrue(
            shouldRetryGenerationStreamFailure(
                failure = HttpException("Rate limit exceeded, please slow down", statusCode = 429),
                retryAttempt = 0,
                maxRetries = 5,
                receivedMeaningfulOutput = false,
            )
        )
    }

    @Test
    fun `a deterministic 4xx still yields to max-retries and cancellation precedence`() {
        assertFalse(
            "receivedMeaningfulOutput still wins",
            shouldRetryGenerationStreamFailure(
                failure = HttpException("client error", statusCode = 429),
                retryAttempt = 0,
                maxRetries = 5,
                receivedMeaningfulOutput = true,
            )
        )
        assertFalse(
            "max retries still wins",
            shouldRetryGenerationStreamFailure(
                failure = HttpException("client error", statusCode = 429),
                retryAttempt = 5,
                maxRetries = 5,
                receivedMeaningfulOutput = false,
            )
        )
    }

    // upstream 3a6ee1224 (#2477): OpenRouter admission-control 429 自动重试
    private fun admission(retryAfter: kotlin.time.Duration? = null) = HttpException(
        "Retry shortly.",
        statusCode = 429,
        retryAfter = retryAfter,
        limitSource = "openrouter_admission_control",
    )

    @Test
    fun `retries the openrouter admission 429`() {
        assertTrue(admission().isAdmissionRetryable())
        assertTrue(
            shouldRetryGenerationStreamFailure(
                failure = admission(),
                retryAttempt = 0,
                maxRetries = 3,
                receivedMeaningfulOutput = false,
            )
        )
    }

    @Test
    fun `only retries the admission 429 when its limit source matches`() {
        assertFalse(HttpException("slow down", statusCode = 429).isAdmissionRetryable())
        assertFalse(HttpException("x", statusCode = 429, limitSource = "free_model").isAdmissionRetryable())
        assertFalse(HttpException("x", statusCode = 503, limitSource = "openrouter_admission_control").isAdmissionRetryable())
    }

    @Test
    fun `admission 429 waits 5 15 30 seconds by default and respects retry-after`() {
        val error = admission()
        assertEquals(5_000L, generationStreamRetryDelayMs(0, error))
        assertEquals(15_000L, generationStreamRetryDelayMs(1, error))
        assertEquals(30_000L, generationStreamRetryDelayMs(2, error))
        assertEquals(30_000L, generationStreamRetryDelayMs(9, error))
        assertEquals(7_000L, generationStreamRetryDelayMs(0, admission(7.seconds)))
        assertEquals(60_000L, generationStreamRetryDelayMs(0, admission(120.seconds)))
        // 普通失败仍走原来的 750ms 起步、上限 4s
        assertEquals(750L, generationStreamRetryDelayMs(0, IOException("reset")))
        assertEquals(4_000L, generationStreamRetryDelayMs(9, IOException("reset")))
    }

    @Test
    fun `admission 429 is retried even when its message looks like a quota error`() {
        val wrapped = HttpException(
            "RESOURCE_EXHAUSTED: openrouter admission control",
            statusCode = 429,
            limitSource = "openrouter_admission_control",
        )
        assertTrue(
            shouldRetryGenerationStreamFailure(
                failure = wrapped,
                retryAttempt = 1,
                maxRetries = 3,
                receivedMeaningfulOutput = false,
            )
        )
    }

    @Test
    fun `admission 429 still honours max-retries and received output`() {
        assertFalse(
            shouldRetryGenerationStreamFailure(
                failure = admission(),
                retryAttempt = 3,
                maxRetries = 3,
                receivedMeaningfulOutput = false,
            )
        )
        assertFalse(
            shouldRetryGenerationStreamFailure(
                failure = admission(),
                retryAttempt = 0,
                maxRetries = 3,
                receivedMeaningfulOutput = true,
            )
        )
    }
}
