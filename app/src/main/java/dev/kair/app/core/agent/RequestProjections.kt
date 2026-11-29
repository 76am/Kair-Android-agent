package dev.kair.app.core.agent

import dev.kair.app.core.model.ChatMessage
import dev.kair.app.core.model.Part
import dev.kair.app.core.storage.AttachmentStore

/**
 * 请求期的历史投影：图片预算 + 附件水合（U123）。
 *
 * 两条都只作用于**请求副本**，不回写内存 / 日志（日志里图片始终是引用式，界面上仍看得到原图）。
 * 顺序是硬性的：**先预算、后水合** —— 先水合就等于先把几十 MB 的 base64 拉进堆里，
 * 那正是 U123 崩溃现场（5 张 5.7MB 截图 → 36M 字符请求 → `toString()` OOM）。
 *
 * 放在独立文件里而不是 `TurnExecutor` 里：那边已经贴着体量守卫的上限，而这一段
 * 「按体积裁剪 + 按引用读回」是一个完整概念，值得单独命名与单测。
 */
internal object RequestProjections {

    /** 图片预算提示的键（命名空间归本功能，覆盖式，不累计）。 */
    private const val IMAGE_BUDGET_NOTICE = "image-budget"

    /**
     * 请求期的完整投影：修复配对 → 图片预算 → 附件水合。`TurnExecutor` 只调这一句，
     * 顺序由这里守住（预算必须在水合前）。
     */
    fun project(
        attachments: AttachmentStore,
        diagnostics: Diagnostics,
        visible: List<ChatMessage>,
    ): List<ChatMessage> {
        val fitted = fitImageBudget(attachments, diagnostics, HistorySanitizer.repairHistory(visible))
        return hydrateAttachments(attachments, fitted.messages)
    }

    /**
     * 按 [ImageRequestBudget] 裁剪请求里的图片，并把「省略了几张」写进诊断
     * （界面上要看得见，否则模型少看了图却没人知道为什么）。
     */
    private fun fitImageBudget(
        attachments: AttachmentStore,
        diagnostics: Diagnostics,
        messages: List<ChatMessage>,
    ): ImageRequestBudget.Fitted {
        val fitted = ImageRequestBudget.fit(messages) { image ->
            ImageRequestBudget.sizeOf(attachments, image)
        }
        diagnostics.recordNotice(
            IMAGE_BUDGET_NOTICE,
            if (fitted.droppedImages > 0) {
                "本次请求的图片超出体积预算，已省略较早的 ${fitted.droppedImages} 张（只发最近的那张）。"
            } else {
                ""
            },
        )
        return fitted
    }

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
