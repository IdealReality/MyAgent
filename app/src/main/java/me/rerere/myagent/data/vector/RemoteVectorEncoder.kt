package me.rerere.myagent.data.vector

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.float
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.myagent.utils.JsonInstant
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * 远程 embedding 后端：把编码请求发给一个 OpenAI 兼容的 `/embeddings` 端点
 * （LM Studio 的 1234、new-api 的 3000，或者任何同形状的服务）。
 *
 * 它存在的理由：本地 GGUF 模型要占几百 MB 原生内存，而一台常开的机器上已经有
 * bge-m3 这种更强的模型。把编码放出去，手机上省下的是内存，功能一点没少。
 *
 * **多端点**：provider 的 baseUrl 在这台机器上是多行的（家里 LAN / Tailscale /
 * 公网各一行）。只取第一行的话，出了家门里面先那一行就宁不通，记忆检索会
 * 静静地退回字面命中。所以这里按顺序试，记住上次成功的那一条。
 *
 * `load` / `unload` 是空实现，因为这里没有可载入的本地状态：[ready] 恒为 true。
 * 真正的失败发生在 [encode] 的网络调用上，由 [EmbeddingRuntime] 的 runCatching 接住，
 * 调用方看到的仍然是一次正常的降级，不是一个炸穿的协程。
 */
class RemoteVectorEncoder(
    private val baseUrls: List<String>,
    private val apiKey: String,
    private val modelId: String,
) : VectorEncoder {

    override val ready: Boolean = true

    /** 上次成功的端点下标。下次从它开始试，回家 / 出门都只多一次超时。 */
    @Volatile
    private var preferred: Int = 0

    override suspend fun load(path: String) {
        // 远程模型没有本地状态需要载入。
    }

    override suspend fun unload() {
        // 同上：HTTP 调用结束后什么都不留。
    }

    override suspend fun encode(text: String, isQuery: Boolean): FloatArray =
        withContext(Dispatchers.IO) {
            if (baseUrls.isEmpty()) error("remote embedding has no endpoint")
            var last: Throwable? = null
            for (offset in baseUrls.indices) {
                val index = (preferred + offset) % baseUrls.size
                try {
                    val vector = request(baseUrls[index], text)
                    preferred = index
                    return@withContext vector
                } catch (failure: Throwable) {
                    // 只有「这个端点不行」才换下一个；请求本身错了（比如 model 不存在）
                    // 换三次也是同一个 400，徒增延迟。
                    if (!isEndpointFailure(failure)) throw failure
                    last = failure
                }
            }
            throw last ?: IllegalStateException("no remote embedding endpoint reachable")
        }

    private fun request(base: String, text: String): FloatArray {
        val body = buildJsonObject {
            put("model", modelId)
            put("input", text)
        }.toString()
        val request = Request.Builder()
            .url(base.trimEnd('/') + "/embeddings")
            .post(body.toRequestBody(JSON_MEDIA))
            .apply {
                if (apiKey.isNotBlank()) header("Authorization", "Bearer $apiKey")
            }
            .build()
        client.newCall(request).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw RemoteHttpException(response.code, raw.take(200))
            }
            val root = JsonInstant.parseToJsonElement(raw).jsonObject
            val data = root["data"]?.jsonArray
                ?: error("remote embedding response has no data[]")
            val first = data.firstOrNull()?.jsonObject
                ?: error("remote embedding data[] is empty")
            val embedding = first["embedding"]?.jsonArray
                ?: error("remote embedding item has no embedding[]")
            return FloatArray(embedding.size) { embedding[it].jsonPrimitive.float }
        }
    }

    /** 网络层失败，或而这个端点说不了话（5xx / 429 / 404）——都值得换下一个。 */
    private fun isEndpointFailure(t: Throwable): Boolean =
        t is IOException ||
            (t is RemoteHttpException && (t.code >= 500 || t.code == 429 || t.code == 408 || t.code == 404))

    private class RemoteHttpException(val code: Int, val body: String) :
        IllegalStateException("remote embedding HTTP $code: $body")

    private companion object {
        val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        /** 一次编码最多等两分钟：bge-m3 在 CPU 上编码 8000 字符不便宜。 */
        val client: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .build()
    }
}
