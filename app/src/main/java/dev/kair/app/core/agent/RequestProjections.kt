package dev.kair.app.core.agent

import dev.kair.app.core.model.ChatMessage
import dev.kair.app.core.model.Part
import dev.kair.app.core.storage.AttachmentStore

/**
 * 请求期的历史投影：附件水合。
 *
 * U123 曾在这里加过「图片体积预算」：把较早的图降级成占位文本，只发最近的一张。
 * 那一步**改写了已有回合的 wire 字节** —— 新图一进来就可能挤掉旧图，缓存前缀随即整段失效
 * （`AGENTS.md` §3：为某次请求改写上下文时，只能追加到末尾，不得改写 / 删除 / 重排已有回合）。
 * OOM 已由传输层的流式 body 与入库单图字节上限兜住，这里不再裁剪历史：
 * 投影只做「修复配对 + 按引用读回」，对同一份历史逐字节稳定。
 *
 * 放在独立文件里而不是 `TurnExecutor` 里：那边已经贴着体量守卫的上限，而
 * 「修复配对 + 按引用读回」是一个完整概念，值得单独命名与单测。
 */
internal object RequestProjections {

    /**
     * 请求期的完整投影：修复配对 → 附件水合。`TurnExecutor` 只调这一句。
     *
     * 历史按原样保留（不删图、不换位），只把「引用式」图片水合成 base64。
     */
    fun project(
        attachments: AttachmentStore,
        visible: List<ChatMessage>,
    ): List<ChatMessage> = hydrateAttachments(attachments, HistorySanitizer.repairHistory(visible))

    /**
     * 请求期水合：把「引用式」图片按内容读回 base64，供传输层序列化。
     *
     * 内容寻址 → 同一引用永远水合出同一字节，故不破坏请求前缀的缓存稳定性。读不到本体
     * （文件缺失）时保留引用式部件，由传输层跳过该图，不阻断本次请求。
     */
    private fun hydrateAttachments(attachments: AttachmentStore, messages: List<ChatMessage>): List<ChatMessage> =
        messages.map { m ->
            if (m.images.none { it.ref != null && it.base64.isNullOrBlank() }) {
                m
            } else {
                m.copy(
                    parts = m.parts.map { p ->
                        val ref = (p as? Part.Image)?.ref
                        if (p is Part.Image && ref != null && p.base64.isNullOrBlank()) {
                            attachments.read(ref)?.let { p.copy(base64 = it) } ?: p
                        } else {
                            p
                        }
                    },
                )
            }
        }
}
