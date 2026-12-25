package me.rerere.ai.provider.providers.openai

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.VideoGenerationParams
import me.rerere.ai.ui.ImageAspectRatio
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * 端到端验证：一个自建网关（new-api / agent2api 形状）只需要一个 base URL，
 * 聊天之外的两套表面也能被自动选中。
 *
 *  - 视频：`POST /videos` → `GET /videos/{id}` → `GET /videos/{id}/content`
 *  - 生图：`/images/generations` 不存在（404）时自动降级 `chat/completions`，并记住结论
 */
class OpenAIProviderGatewayProtocolTest {
    private val client = OkHttpClient()
    private var server: HttpServer? = null
    private var executor: java.util.concurrent.ExecutorService? = null

    @After
    fun tearDown() {
        server?.stop(0)
        executor?.shutdownNow()
    }

    private fun start(handler: (HttpExchange) -> Unit): String {
        val created = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val pool = Executors.newCachedThreadPool()
        created.createContext("/") { exchange -> handler(exchange) }
        created.executor = pool
        created.start()
        server = created
        executor = pool
        return "http://127.0.0.1:${created.address.port}/v1"
    }

    private fun respond(exchange: HttpExchange, code: Int, body: String, contentType: String = "application/json") {
        val bytes = body.toByteArray()
        exchange.responseHeaders.add("Content-Type", contentType)
        exchange.sendResponseHeaders(code, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun newProvider() = OpenAIProvider(client)

    private fun videoSetting(baseUrl: String = "http://127.0.0.1:1/v1") = ProviderSetting.OpenAI(
        baseUrl = baseUrl,
        apiKey = "test-key",
        models = emptyList(),
    )

    private val videoModel = Model(modelId = "veo-3.1", displayName = "veo-3.1", type = ModelType.VIDEO)

    @Test
    fun `gateway video runs submit, poll and content download`() = runBlocking {
        val submitBodies = mutableListOf<String>()
        val pollCalls = AtomicInteger()
        val contentCalls = AtomicInteger()
        val baseUrl = start { exchange ->
            val path = exchange.requestURI.path
            when {
                exchange.requestMethod == "POST" && path == "/v1/videos" -> {
                    submitBodies += exchange.requestBody.readBytes().decodeToString()
                    respond(
                        exchange,
                        200,
                        """{"id":"task_1","task_id":"task_1","object":"video","status":"queued","progress":0}""",
                    )
                }

                exchange.requestMethod == "GET" && path == "/v1/videos/task_1" -> {
                    pollCalls.incrementAndGet()
                    respond(
                        exchange,
                        200,
                        """{"id":"task_1","object":"video","status":"completed","progress":100}""",
                    )
                }

                exchange.requestMethod == "GET" && path == "/v1/videos/task_1/content" -> {
                    contentCalls.incrementAndGet()
                    assertEquals("Bearer test-key", exchange.requestHeaders.getFirst("Authorization"))
                    val bytes = byteArrayOf(1, 2, 3, 4)
                    exchange.responseHeaders.add("Content-Type", "video/mp4")
                    exchange.sendResponseHeaders(200, bytes.size.toLong())
                    exchange.responseBody.use { it.write(bytes) }
                }

                else -> respond(
                    exchange,
                    404,
                    """{"error":{"message":"Invalid URL (${exchange.requestMethod} $path)"}}""",
                )
            }
        }

        val items = newProvider().generateVideo(
            videoSetting(baseUrl),
            VideoGenerationParams(
                model = videoModel,
                prompt = "a cat",
                aspectRatio = ImageAspectRatio.LANDSCAPE,
                durationSeconds = 5,
                numOfVideos = 1,
            ),
        ).toList()

        assertEquals(1, items.size)
        assertEquals("AQIDBA==", items.first().data) // base64(0x01 0x02 0x03 0x04)
        assertEquals("video/mp4", items.first().mimeType)
        assertEquals(1, pollCalls.get())
        assertEquals(1, contentCalls.get())

        // Gateway dialect: new-api reads `duration`; `seconds` only appears after a rejection.
        val body = submitBodies.single()
        assertTrue("expected duration in $body", body.contains("\"duration\":5"))
        assertTrue("expected 1280x720 in $body", body.contains("1280x720"))
        assertTrue("no OpenAI-only fields on the first attempt: $body", !body.contains("\"seconds\""))
    }

    @Test
    fun `unknown field rejection retries with the OpenAI dialect`() = runBlocking {
        val submitBodies = mutableListOf<String>()
        val baseUrl = start { exchange ->
            val path = exchange.requestURI.path
            when {
                exchange.requestMethod == "POST" && path == "/v1/videos" -> {
                    val body = exchange.requestBody.readBytes().decodeToString()
                    submitBodies += body
                    if (submitBodies.size == 1) {
                        respond(
                            exchange,
                            400,
                            """{"error":{"message":"Unknown parameter: 'duration'.","type":"invalid_request_error"}}""",
                        )
                    } else {
                        respond(
                            exchange,
                            200,
                            """{"id":"task_2","object":"video","status":"queued","progress":0}""",
                        )
                    }
                }

                exchange.requestMethod == "GET" && path == "/v1/videos/task_2" ->
                    respond(exchange, 200, """{"id":"task_2","status":"completed"}""")

                exchange.requestMethod == "GET" && path == "/v1/videos/task_2/content" -> {
                    val bytes = byteArrayOf(9, 9)
                    exchange.sendResponseHeaders(200, bytes.size.toLong())
                    exchange.responseBody.use { it.write(bytes) }
                }

                else -> respond(exchange, 404, "{}")
            }
        }

        val items = newProvider().generateVideo(
            videoSetting(baseUrl),
            VideoGenerationParams(
                model = Model(modelId = "sora-2", displayName = "sora-2", type = ModelType.VIDEO),
                prompt = "a dog",
                aspectRatio = ImageAspectRatio.LANDSCAPE,
                durationSeconds = 5,
                numOfVideos = 1,
            ),
        ).toList()

        assertEquals(2, submitBodies.size)
        assertTrue(submitBodies[0].contains("\"duration\":5"))
        assertTrue("retry must use seconds: ${submitBodies[1]}", submitBodies[1].contains("\"seconds\":\"5\""))
        assertTrue("retry must drop duration: ${submitBodies[1]}", !submitBodies[1].contains("\"duration\""))
        assertEquals("CQk=", items.single().data)
    }

    @Test
    fun `image generation falls back to chat once and remembers it`() = runBlocking {
        val generationCalls = AtomicInteger()
        val chatCalls = AtomicInteger()
        val baseUrl = start { exchange ->
            val path = exchange.requestURI.path
            when {
                exchange.requestMethod == "POST" && path == "/v1/images/generations" -> {
                    generationCalls.incrementAndGet()
                    respond(
                        exchange,
                        404,
                        """{"error":{"message":"Invalid URL (POST /v1/images/generations)","type":"invalid_request_error"}}""",
                    )
                }

                exchange.requestMethod == "POST" && path == "/v1/chat/completions" -> {
                    chatCalls.incrementAndGet()
                    respond(
                        exchange,
                        200,
                        """{"choices":[{"message":{"role":"assistant","images":[{"image_url":{"url":"data:image/png;base64,iVBORw0KGgo="}}]}}]}""",
                    )
                }

                else -> respond(exchange, 404, """{"error":{"message":"Invalid URL"}}""")
            }
        }

        val setting = ProviderSetting.OpenAI(baseUrl = baseUrl, apiKey = "test-key", models = emptyList())
        val params = ImageGenerationParams(
            model = Model(modelId = "gpt-image-1", displayName = "gpt-image-1", type = ModelType.IMAGE),
            prompt = "a red cube",
            numOfImages = 1,
            aspectRatio = ImageAspectRatio.SQUARE,
        )

        // 生产里 ProviderManager 只注册一个 provider 实例；"记住降级"就是实例级缓存。
        val provider = newProvider()
        val first = provider.generateImage(setting, params).toList()
        assertEquals("iVBORw0KGgo=", first.single().data)
        assertEquals(1, generationCalls.get())
        assertEquals(1, chatCalls.get())

        // Second call must skip the missing endpoint entirely — the fallback is remembered.
        val second = provider.generateImage(setting, params).toList()
        assertEquals("iVBORw0KGgo=", second.single().data)
        assertEquals("second call must not hit the missing endpoint", 1, generationCalls.get())
        assertEquals(2, chatCalls.get())
    }
}
