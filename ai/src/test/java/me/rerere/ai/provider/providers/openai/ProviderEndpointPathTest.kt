package me.rerere.ai.provider.providers.openai

import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.endpointUrl
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 端点路径不再可配置：用户只给一个 base URL，对话、图像、视频三套表面由代码按协议拼接。
 * 这里锁住那条拼接契约——尤其是带尾斜杠的 base URL（用户在输入框里很常见）。
 */
class ProviderEndpointPathTest {
    private fun provider(baseUrl: String) = ProviderSetting.OpenAI(baseUrl = baseUrl)

    @Test
    fun `chat url joins straight when base has no trailing slash`() {
        assertEquals(
            "http://192.168.0.10:3000/v1/chat/completions",
            provider("http://192.168.0.10:3000/v1").urlFor(ProviderSetting.OpenAI.CHAT_COMPLETIONS_PATH),
        )
    }

    @Test
    fun `trailing slash on base does not double the slash`() {
        assertEquals(
            "https://gw.example.com/v1/images/generations",
            provider("https://gw.example.com/v1/").urlFor("/images/generations"),
        )
    }

    @Test
    fun `responses path is independent of the chat path`() {
        val setting = provider("https://gw.example.com/v1")
        assertEquals(
            "https://gw.example.com/v1/responses",
            setting.urlFor(ProviderSetting.OpenAI.RESPONSES_PATH),
        )
        assertEquals(
            "https://gw.example.com/v1/videos",
            setting.urlFor(OPENAI_VIDEO_SUBMIT_PATH),
        )
    }

    @Test
    fun `shared join normalises every shape a base url can arrive in`() {
        // Claude, Google, models and balance endpoints all go through this one function, so the
        // matrix is asserted once here instead of once per provider.
        assertEquals("https://api.x/v1/models", endpointUrl("https://api.x/v1", "/models"))
        assertEquals("https://api.x/v1/models", endpointUrl("https://api.x/v1/", "/models"))
        assertEquals("https://api.x/v1/models", endpointUrl("https://api.x/v1///", "models"))
        assertEquals("https://api.x/v1/c?x=1", endpointUrl("https://api.x/v1/", "c?x=1"))
    }
}
