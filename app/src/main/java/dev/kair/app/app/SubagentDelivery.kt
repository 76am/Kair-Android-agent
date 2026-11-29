package dev.kair.app.app

import dev.kair.app.core.agent.AgentSession
import dev.kair.app.core.subagent.subagentNoteMarker

/**
 * 后台子智能体的完成通知：与后台任务**同一条** note 通道（`steer(systemNote = true)`），
 * 只追加到历史尾部，不改写任何已有消息 —— 缓存前缀不受影响。
 *
 * 父会话已关闭 / 被淘汰时查不到会话，投递直接失败、通知随会话消失（与 `background_task`
 * 的口径一致）。判重头部是 `[subagent <id>:`，与后台任务的头部互不相认。
 */
internal suspend fun deliverSubagentNote(
    provider: () -> AgentSession?,
    subagentId: String,
    note: String,
) {
    deliverNoteWithMarker({ provider()?.let(::sessionNoteSink) }, subagentNoteMarker(subagentId), note)
}
