package me.rerere.ai.provider.providers.openai

import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.ui.ImageAspectRatio
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 网关模型类型识别的边界：只认明确的媒体词根，普通对话模型一律 CHAT。
 * 这些 id 取自用户自建网关（new-api / agent2api）实际返回的模型清单形状。
 */
class GatewayMediaProtocolTest {

    @Test
    fun `image models are recognised`() {
        listOf(
            "gpt-image-1",
            "gpt-image-1-mini",
            "dall-e-3",
            "dalle-3",
            "black-forest-labs/FLUX.1-schnell",
            "stable-diffusion-3.5-large",
            "sd3.5-large",
            "bytedance-seedream-4-0",
            "imagen-4.0-generate-001",
            "qwen-image",
            "qwen-image-plus",
            "gemini-3-pro-image-preview",
            "gemini-2.5-flash-image",
            "grok-2-image",
        ).forEach { id ->
            assertEquals("$id should be IMAGE", MediaModelKind.IMAGE, inferMediaModelKind(id))
        }
    }

    @Test
    fun `video models are recognised`() {
        listOf(
            "veo-3.1-generate-preview",
            "veo3",
            "sora-2",
            "sora-2-pro",
            "kling-v2-1-master",
            "doubao-seedance-1-0-pro",
            "minimax-hailuo-02",
            "cogvideox-3",
            "wan2.2-t2v-plus",
            "wan2.1-i2v-turbo",
            "ltx-video",
            "hunyuan-video",
        ).forEach { id ->
            assertEquals("$id should be VIDEO", MediaModelKind.VIDEO, inferMediaModelKind(id))
        }
    }

    @Test
    fun `chat models are not swept into media`() {
        listOf(
            "deepseek-v4.1-flash",
            "gpt-5.4",
            "claude-sonnet-4.6",
            "gemini-3-pro-preview",
            "qwen3.8-max",
            "glm-5.3",
            "grok-4",
            "kimi-k3",
            "MiniMax-M3",
        ).forEach { id ->
            assertEquals("$id should be CHAT", MediaModelKind.CHAT, inferMediaModelKind(id))
        }
    }

    @Test
    fun `media models carry the modality the pickers filter on`() {
        val image = gatewayModelFromId("gpt-image-1")
        assertEquals(ModelType.IMAGE, image.type)
        assertTrue(Modality.IMAGE in image.outputModalities)

        val video = gatewayModelFromId("veo-3.1")
        assertEquals(ModelType.VIDEO, video.type)
        assertTrue(Modality.VIDEO in video.outputModalities)

        val chat = gatewayModelFromId("deepseek-v4.1-flash")
        assertEquals(ModelType.CHAT, chat.type)
        assertEquals(listOf(Modality.TEXT), chat.outputModalities)
    }

    @Test
    fun `stored models are upgraded but never downgraded`() {
        val chat = Model(modelId = "sora-2", displayName = "sora-2")
        val upgraded = chat.upgradedMediaKind()
        assertEquals(ModelType.VIDEO, upgraded.type)
        assertTrue(Modality.VIDEO in upgraded.outputModalities)

        // A user who deliberately typed a model as IMAGE keeps it even when the id looks video-ish
        // — only CHAT → media is ever rewritten.
        val manual = Model(modelId = "some-video-thing", displayName = "x", type = ModelType.IMAGE)
        assertEquals(ModelType.IMAGE, manual.upgradedMediaKind().type)

        val untouched = Model(modelId = "gpt-5.4", displayName = "gpt-5.4")
        assertEquals(untouched, untouched.upgradedMediaKind())
    }

    @Test
    fun `page model selection falls back only when the current id is unusable`() {
        val chat = Model(modelId = "deepseek-v4.1-flash", displayName = "chat")
        val image = Model(modelId = "gpt-image-1", displayName = "img", type = ModelType.IMAGE)
        val video = Model(modelId = "veo-3.1", displayName = "vid", type = ModelType.VIDEO)
        val all = listOf(chat, image, video)

        // A valid selection is left alone.
        assertEquals(video.id, pickMediaModelId(video.id, all, ModelType.VIDEO))
        // Deleted / unset id -> first model of that type.
        assertEquals(video.id, pickMediaModelId(null, all, ModelType.VIDEO))
        // Id pointing at a chat model -> same fallback, per media type.
        assertEquals(video.id, pickMediaModelId(chat.id, all, ModelType.VIDEO))
        assertEquals(image.id, pickMediaModelId(chat.id, all, ModelType.IMAGE))
        // No model of that type -> keep whatever the user had (null means "do nothing").
        assertNull(pickMediaModelId(chat.id, listOf(chat), ModelType.VIDEO))
    }

    @Test
    fun `video submit bodies use one dialect at a time`() {
        val gateway = buildGatewayVideoCreateBody(
            modelId = "wan2.2-t2v-plus",
            prompt = "a cat",
            aspectRatio = ImageAspectRatio.LANDSCAPE,
            durationSeconds = 5,
            firstFrameDataUri = "data:image/png;base64,AAAA",
            flavor = VideoSubmitFlavor.GATEWAY,
        ).jsonObject
        assertEquals("5", gateway["duration"]?.jsonPrimitive?.content)
        assertEquals("data:image/png;base64,AAAA", gateway["image"]?.jsonPrimitive?.content)
        assertNull(gateway["seconds"])

        val openAi = buildGatewayVideoCreateBody(
            modelId = "sora-2",
            prompt = "a cat",
            aspectRatio = ImageAspectRatio.PORTRAIT,
            durationSeconds = 8,
            firstFrameDataUri = "data:image/png;base64,AAAA",
            flavor = VideoSubmitFlavor.OPENAI,
        ).jsonObject
        assertEquals("8", openAi["seconds"]?.jsonPrimitive?.content)
        assertEquals("720x1280", openAi["size"]?.jsonPrimitive?.content)
        assertNull(openAi["duration"])
        assertNull(openAi["image"])
    }

    @Test
    fun `task envelopes read the id and status from all gateway shapes`() {
        // new-api / OpenAI Sora create response.
        val created = parseVideoTaskEnvelope(
            """{"id":"vid_123","task_id":"vid_123","object":"video","status":"queued","progress":0}""",
        )
        assertEquals("vid_123", created.id)
        assertEquals("queued", created.status)
        assertNull(created.url)

        // Task that finished with the clip URL inline.
        val done = parseVideoTaskEnvelope(
            """{"id":"vid_123","status":"completed","url":"https://cdn.example/v.mp4"}""",
        )
        assertEquals("completed", done.status)
        assertEquals("https://cdn.example/v.mp4", done.url)

        // Legacy per-vendor shapes some aggregators still emit.
        val legacy = parseVideoTaskEnvelope(
            """{"task_id":"t1","status":"FAILURE","fail_reason":"no GPU"}""",
        )
        assertEquals("t1", legacy.id)
        assertEquals("no GPU", legacy.error)

        val nested = parseVideoTaskEnvelope(
            """{"id":"t2","status":"succeeded","output":{"url":"https://cdn.example/x.mp4"}}""",
        )
        assertEquals("https://cdn.example/x.mp4", nested.url)
    }

    @Test
    fun `only missing fields trigger the OpenAI dialect retry`() {
        assertEquals(
            true,
            isUnknownParameterRejection(400, """{"error":{"message":"Unknown parameter: 'duration'."}}"""),
        )
        assertEquals(
            true,
            isUnknownParameterRejection(400, """{"error":{"message":"additional properties are not allowed"}}"""),
        )
        assertEquals(false, isUnknownParameterRejection(401, "unknown parameter"))
        assertEquals(false, isUnknownParameterRejection(400, """{"error":{"message":"prompt is required"}}"""))
    }

    @Test
    fun `image endpoint fallback only fires when the path is missing`() {
        // A gateway that has no /images/generations (new-api answers this JSON body for an
        // unrouted URL).
        assertTrue(
            shouldFallbackToChatImageEndpoint(
                404,
                """{"error":{"message":"Invalid URL (POST /v1/images/generations)","type":"invalid_request_error"}}""",
            ),
        )
        assertTrue(shouldFallbackToChatImageEndpoint(404, "<html>404</html>"))
        assertTrue(shouldFallbackToChatImageEndpoint(405, ""))
        // The path exists; the model does not. Retrying on chat would hide the real error.
        assertFalse(
            shouldFallbackToChatImageEndpoint(
                404,
                """{"error":{"message":"model gpt-image-9 not found","type":"invalid_request_error"}}""",
            ),
        )
        assertFalse(shouldFallbackToChatImageEndpoint(400, """{"error":{"message":"bad prompt"}}"""))
        assertFalse(shouldFallbackToChatImageEndpoint(500, "internal error"))
    }
}
