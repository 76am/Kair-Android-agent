package dev.kair.app.core.subagent

/**
 * 后台子智能体的对外文本：启动回执（工具结果）与完成通知（system note）。
 *
 * 面向模型的文本一律英文（`AGENTS.md` §4）。通知正文只带输出尾部，全文由
 * [SubagentManager] 落到 [SUBAGENT_OUTPUT_DIR]，模型需要细节时自己 `read`。
 */

/** 通知头部标记：判重按它匹配（`hasNoteMarked`，与后台任务按完整头部判重的口径一致）。 */
internal fun subagentNoteMarker(id: String): String = "[subagent $id:"

/** 后台子智能体全文落盘目录（相对工作区，宿主可见）。 */
internal const val SUBAGENT_OUTPUT_DIR = ".kair/subagents"

internal const val SUBAGENT_NOTE_TAIL_CHARS = 6_000
internal const val SUBAGENT_NOTE_TAIL_LINES = 120

/**
 * 结果种类：只由 `runTask` 的返回文本判定 —— 失败文本统一以 [SubagentManager.ERROR_PREFIX]
 * 开头，其余分支的文案（timeout / killed）由 `SubagentManager` 自己产出，属稳定字面量。
 */
internal fun subagentNoteKind(output: String): String = when {
    !output.startsWith(SubagentManager.ERROR_PREFIX) -> "finished"
    output.contains("stopped by user") -> "stopped by user"
    output.contains("timed out") -> "timed out"
    else -> "failed"
}

/** 完成通知正文（`isSystemNote` 的 user 消息，装配时再包 `<system-note>` 标签）。 */
internal fun subagentNote(
    id: String,
    name: String,
    prompt: String,
    output: String,
    fullPath: String?,
): String = buildString {
    append(subagentNoteMarker(id)).append(' ').append(subagentNoteKind(output)).append("]\n")
    append("Name: ").append(name.trim().ifBlank { "subagent" }).append('\n')
    append("Task: ").append(prompt.lineSequence().first().trim()).append('\n')
    if (fullPath != null) append("Full output: ").append(fullPath).append('\n')
    append("--- final output ---\n")
    append(subagentTail(output)).append('\n')
    append("This is an automated completion notice from the subagent manager, not a user message.")
}

/** 启动回执：模型据此知道「已起跑、别等」。 */
internal fun subagentStartedText(id: String, type: SubagentType, timeoutMillis: Long?): String {
    val timeout = if (timeoutMillis == null) "no timeout" else "timeout ${timeoutMillis / 1000}s"
    return "Started subagent $id (type ${type.name.lowercase()}, $timeout) in the background.\n" +
        "You will receive a system note with its final output when it finishes - do not wait or poll it.\n" +
        "Continue with unrelated work or end your turn; the subagents panel can stop it."
}

/** 取尾部：先按行、再按字符，截断时以 `…` 起始，避免把半行当正文读。 */
internal fun subagentTail(text: String): String {
    val trimmed = text.trimEnd()
    val lines = trimmed.lineSequence().toList()
    val byLines = if (lines.size <= SUBAGENT_NOTE_TAIL_LINES) {
        trimmed
    } else {
        lines.takeLast(SUBAGENT_NOTE_TAIL_LINES).joinToString("\n")
    }
    return if (byLines.length <= SUBAGENT_NOTE_TAIL_CHARS) {
        byLines
    } else {
        "…\n" + byLines.takeLast(SUBAGENT_NOTE_TAIL_CHARS)
    }
}
