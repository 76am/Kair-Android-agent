package dev.kair.app.core.ai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 大请求体的流式序列化（U123）。
 *
 * 判据只有一条：**两条路径的字节必须逐字一致** —— 小请求体走 `toString()`，大请求体走
 * 临时文件流式写。任何转义差异都会变成缓存前缀漂移或端点 400，所以这里直接对拍。
 */
class JsonBodyTest {

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    private fun bytesOf(body: okhttp3.RequestBody): String {
        val buffer = Buffer()
        body.writeTo(buffer)
        return buffer.readUtf8()
    }

    private fun sample(): JsonObject = buildJsonObject {
        put("model", "m")
        putJsonArray("messages") {
            add(buildJsonObject { put("role", "user"); put("content", "你好 \"quoted\" \\slash\\ line\nbreak\ttab") })
            add(buildJsonObject { put("role", "tool"); put("tool_call_id", "c1"); put("content", "") })
        }
        putJsonObject("options") {
            put("temperature", 0.7)
            put("flag", true)
            put("nothing", Json.parseToJsonElement("null"))
        }
    }

    @Test
    fun `small bodies keep the toString path byte for byte`() {
        val body = sample()
        val wire = bytesOf(jsonRequestBody(body, jsonMedia))
        assertEquals("小请求体必须与 JsonObject.toString() 逐字一致", body.toString(), wire)
    }

    @Test
    fun `oversized bodies stream to the wire without changing a byte`() {
        // 5M 字符的 base64 桩：超过 JSON_INLINE_LIMIT_BYTES，必须走临时文件那条路。
        val blob = "A".repeat(JSON_INLINE_LIMIT_BYTES.toInt() + 1_000)
        val body = buildJsonObject {
            put("model", "m")
            putJsonArray("messages") {
                add(buildJsonObject { put("role", "user"); put("content", blob) })
            }
        }
        val request = jsonRequestBody(body, jsonMedia)
        val wire = bytesOf(request)
        assertEquals("大请求体的字节必须与 toString() 逐字一致", body.toString(), wire)
        assertEquals("contentLength 必须等于真实写入字节", wire.toByteArray(Charsets.UTF_8).size.toLong(), request.contentLength())
    }

    @Test
    fun `escaping matches kotlinx for control characters and quotes`() {
        val tricky = " \" \\ / backspace\b formfeed\u000C end"
        val body = buildJsonObject { put("text", tricky); putJsonArray("keys") { add(tricky) } }
        val request = buildJsonObject {
            put("small", body.toString())
            // 把体积顶到阈值之上，逼出流式路径，再对拍同一份转义。
            put("pad", "x".repeat(JSON_INLINE_LIMIT_BYTES.toInt() + 10))
            put("body", body)
        }
        val wire = bytesOf(jsonRequestBody(request, jsonMedia))
        assertEquals("流式路径的转义必须与 kotlinx 一致", request.toString(), wire)
    }

    @Test
    fun `the estimator stays under the real serialized size for ascii payloads`() {
        val body = sample()
        val estimate = estimateJsonUtf8Bytes(body)
        val actual = body.toString().toByteArray(Charsets.UTF_8).size.toLong()
        assertTrue("ASCII 正文的估算应贴近真实字节（estimate=$estimate actual=$actual）", estimate in (actual / 2)..actual)
    }
}
