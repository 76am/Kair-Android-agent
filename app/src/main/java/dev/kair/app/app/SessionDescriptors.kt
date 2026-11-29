package dev.kair.app.app

import dev.kair.app.core.agent.AgentSession

/**
 * 会话「是否空闲到可淘汰」的唯一判据：不忙、队列空，且没有后台工作在等结果回注。
 *
 * 后台工作包含**工具任务**（`background_task`）与**后台子智能体**：两者都在结束/投递时
 * 往会话里追加通知，而通知只能投给仍在注册表里的会话 —— 提前淘汰等于把结果丢掉。
 */
internal fun sessionDescriptor(
    session: AgentSession,
    hasBackgroundWork: (String) -> Boolean,
) = SessionDescriptor(
    session.id,
    session.workspace,
    !session.isBusy && session.queue.value.isEmpty() && !hasBackgroundWork(session.id),
)
