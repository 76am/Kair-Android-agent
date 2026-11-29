package dev.kair.app.core.agent

import dev.kair.app.core.model.ChatMessage
import dev.kair.app.core.model.Part
import dev.kair.app.core.storage.AttachmentStore

/**
 * 单次请求的**图片体积预算**（U123）。
 *
 * 崩溃现场：一个会话攒了 5 张 5.7MB 的截图，每条新消息都把 36M 字符的 base64 重新发一遍，
 * 传输层序列化时 OOM。入库侧的字节上限（[ImageDownscaler.MAX_STORED_IMAGE_BYTES]）只管**以后**
 * 的图；这个预算管**已经躺在历史里**的图 —— 没有它，老会话一旦中招就永远发不出下一条消息，
 * 只能弃用整个会话。
 *
 * 口径：
 * - **最近一张图永远保留**（那是用户刚拍的，模型必须看见）；再往前的图累计超预算就降级成
 *   一行占位文本。最近那张即使自己超预算也照发 —— 它由 `jsonRequestBody` 的流式路径兜住，
 *   不会再顶爆堆。
 * - 只改**请求副本**，不回写历史与日志（与 [ImageDownscaler] 的「请求期不改历史」一致）；
 *   日志里图片始终是引用式，界面上用户仍看得到原图。
 * - 判定只看体积、不看内容，故同一份历史必然得到同一份投影；预算不变时前缀仍稳定
 *   （新图只会挤掉更旧的图，不会让已保留的图换位置）。
 */
object ImageRequestBudget {

    /**
     * 一次请求里图片本体的总预算（**原始字节**，base64 后约 ×1.33）。
     *
     * 取 3MB：够 6~8 张正常截图（入库上限 1.25MB 的图通常几十到几百 KB），
     * 又远小于会让 `toString()` 顶爆堆的量级。
     */
    const val MAX_REQUEST_IMAGE_BYTES = 3_000_000L

    /** 被降级图片在请求里留下的占位（模型据此知道「这里曾有图，被体积挤掉了」）。 */
    const val PLACEHOLDER = "[image dropped: request image budget exceeded]"

    /** 投影结果：[droppedImages] 为 0 时 [messages] 就是入参本身（不复制、不换手）。 */
    data class Fitted(val messages: List<ChatMessage>, val droppedImages: Int)

    /**
     * 按预算裁剪请求里的图片。[imageBytes] 由调用方给出「这张图会占多少原始字节」——
     * 引用式图片读附件文件大小即可，**不要**为此先把本体读进内存（那正是 OOM 的那一步）。
     */
    fun fit(messages: List<ChatMessage>, imageBytes: (Part.Image) -> Long): Fitted {
        if (messages.none { message -> message.images.isNotEmpty() }) return Fitted(messages, 0)
        var budget = MAX_REQUEST_IMAGE_BYTES
        var seenKept = false
        var dropped = 0
        val out = ArrayList<ChatMessage>(messages.size)
        // 从最新往回收：预算优先给最近的图。
        for (message in messages.asReversed()) {
            if (message.images.isEmpty()) {
                out += message
                continue
            }
            var changed = false
            val parts = message.parts.map { part ->
                val image = part as? Part.Image
                if (image == null) {
                    part
                } else {
                    val size = imageBytes(image)
                    val keep = !seenKept || size <= budget
                    if (keep) {
                        seenKept = true
                        budget -= size
                        part
                    } else {
                        changed = true
                        dropped++
                        Part.Text(PLACEHOLDER)
                    }
                }
            }
            out += if (changed) message.copy(parts = parts) else message
        }
        out.reverse()
        return if (dropped == 0) Fitted(messages, 0) else Fitted(out, dropped)
    }

    /**
     * 图片本体的体积读数：引用式取附件文件大小（不读本体），内联 base64 按长度换算。
     * 文件读不到（缺失）按 0 算 —— 反正水合时也会跳过该图。
     */
    fun sizeOf(attachments: AttachmentStore, image: Part.Image): Long {
        image.ref?.let { ref ->
            return runCatching { attachments.fileFor(ref).length() }.getOrDefault(0L)
        }
        return image.base64?.length?.toLong()?.let { it * 3 / 4 } ?: 0L
    }
}
