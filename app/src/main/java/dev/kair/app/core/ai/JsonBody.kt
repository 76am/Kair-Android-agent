package dev.kair.app.core.ai

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.MediaType
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import okio.buffer
import okio.sink
import java.io.File

/**
 * 大请求体的**流式**序列化（U123）。
 *
 * 崩溃现场：一个带 5 张截图的会话每发一条消息就 OOM —— `body.toString()` 把整个
 * `JsonObject` 拼成一个 String，而 ART 的 String 是 UTF-16（2 字节/字符）：36M 字符的正文
 * 在 StringBuilder 翻倍那一步要 145MB 连续 char[]，堆上限只有 256MB。树本身（base64 原样
 * 躺在 `JsonPrimitive` 里）已经吃掉半截堆，再复制一整串就是压死的那一下。
 *
 * 所以：**小请求体走原路**（`toString()`，字节与历史完全一致，缓存前缀与既有断言不受影响），
 * 只有超过 [JSON_INLINE_LIMIT_BYTES] 的请求体才改成「写临时文件 + 文件体发送」，全程不再
 * 物化整串。`contentLength` 取文件实际长度，因此 `CaptureInterceptor` 那道「先看声明长度
 * 决定要不要抓」的守卫照常生效，OkHttp 的重发 / 重定向也照常可重入（文件还在，可重复读）。
 */

/** 超过这个体积就不再整串 `toString()`。正常会话的单发请求远低于它。 */
internal const val JSON_INLINE_LIMIT_BYTES = 4_000_000L

/** 临时请求体的文件名前缀（清扫时按它认领自己造的文件）。 */
private const val TEMP_PREFIX = "kair-req-"

/**
 * 临时请求体的最长保留时间。正常路径不主动删（`asRequestBody` 的体可被 OkHttp 重发，
 * 提前删会把重发变成 IOException），改由下一次大请求体路径进来时清扫超过这个年龄的残件。
 */
private const val TEMP_MAX_AGE_MILLIS = 60L * 1000L

/**
 * 把请求体变成 OkHttp 的 [RequestBody]。不超过 [JSON_INLINE_LIMIT_BYTES] 时与
 * `body.toString().toRequestBody(mediaType)` 逐字节一致。
 */
internal fun jsonRequestBody(body: JsonObject, mediaType: MediaType): RequestBody {
    if (estimateJsonUtf8Bytes(body) <= JSON_INLINE_LIMIT_BYTES) {
        return body.toString().toRequestBody(mediaType)
    }
    val dir = tempBodyDir()
    sweepStaleTempBodies(dir)
    val file = File(dir, "$TEMP_PREFIX${System.nanoTime()}.json")
    file.sink().buffer().use { sink -> writeJson(sink, body) }
    // contentLength 取落盘后的真实长度：OkHttp 会核对写入字节数，声明值必须精确。
    return file.asRequestBody(mediaType)
}

/**
 * 请求体体积的**下界**估算（只用来选路径，不进报文）。
 *
 * 字符串按「字符数 + 引号」计，ASCII 正文（base64 图片正是这类）就是准确值；含 CJK 的正文
 * 会低估 2~3 倍 —— 低估的后果只是路径退回 `toString()`，那正是改动前的行为，不会更糟。
 */
internal fun estimateJsonUtf8Bytes(element: JsonElement): Long = when (element) {
    is JsonNull -> 4L
    is JsonPrimitive -> element.content.length + 2L
    is JsonArray -> element.sumOf { estimateJsonUtf8Bytes(it) } + element.size + 1L
    is JsonObject -> element.entries.sumOf { (key, value) ->
        key.length + 4L + estimateJsonUtf8Bytes(value)
    } + element.size + 1L
}

/** 递归写出 JSON，转义口径与 `JsonElement.toString()` 一致（见 [writeJsonString]）。 */
private fun writeJson(sink: BufferedSink, element: JsonElement) {
    when (element) {
        is JsonNull -> sink.writeUtf8("null")
        is JsonPrimitive ->
            if (element.isString) writeJsonString(sink, element.content) else sink.writeUtf8(element.content)

        is JsonArray -> {
            sink.writeUtf8("[")
            element.forEachIndexed { index, item ->
                if (index > 0) sink.writeUtf8(",")
                writeJson(sink, item)
            }
            sink.writeUtf8("]")
        }

        is JsonObject -> {
            sink.writeUtf8("{")
            element.entries.forEachIndexed { index, (key, value) ->
                if (index > 0) sink.writeUtf8(",")
                writeJsonString(sink, key)
                sink.writeUtf8(":")
                writeJson(sink, value)
            }
            sink.writeUtf8("}")
        }
    }
}

/**
 * 字符串字面量转义，与 kotlinx `StringJsonOps` 同口径：引号 / 反斜杠 / 常见控制符走短转义，
 * 其余 `≤ 0x1F` 走 `\u00xx`，其它字符原样写出（UTF-8）。
 */
private fun writeJsonString(sink: BufferedSink, text: String) {
    sink.writeUtf8("\"")
    var start = 0
    fun flushUntil(until: Int) {
        if (until > start) sink.writeUtf8(text, start, until)
    }
    text.forEachIndexed { index, c ->
        val escape = when (c) {
            '"' -> "\\\""
            '\\' -> "\\\\"
            '\n' -> "\\n"
            '\t' -> "\\t"
            '\r' -> "\\r"
            '\b' -> "\\b"
            '\u000C' -> "\\f"
            else -> if (c <= '\u001F') "\\u%04x".format(c.code) else null
        }
        if (escape != null) {
            flushUntil(index)
            sink.writeUtf8(escape)
            start = index + 1
        }
    }
    flushUntil(text.length)
    sink.writeUtf8("\"")
}

/** 临时请求体落在 JVM 临时目录（Android 上即应用缓存目录，无需 Context）。 */
private fun tempBodyDir(): File {
    val dir = File(System.getProperty("java.io.tmpdir") ?: ".")
    if (!dir.isDirectory) dir.mkdirs()
    return dir
}

/** 清掉上一次进程留下的残件（正常路径不删，靠年龄兜底，避免打断并发会话的重发）。 */
private fun sweepStaleTempBodies(dir: File) {
    val cutoff = System.currentTimeMillis() - TEMP_MAX_AGE_MILLIS
    dir.listFiles()?.forEach { file ->
        if (file.name.startsWith(TEMP_PREFIX) && file.lastModified() <= cutoff) {
            runCatching { file.delete() }
        }
    }
}
