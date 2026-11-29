package dev.kair.app.core.subagent

import dev.kair.app.core.tools.Tool
import dev.kair.app.core.tools.ToolCategory
import dev.kair.app.core.tools.ToolContext
import dev.kair.app.core.tools.ToolResult
import dev.kair.app.core.tools.bool
import dev.kair.app.core.tools.boolProp
import dev.kair.app.core.tools.int
import dev.kair.app.core.tools.numProp
import dev.kair.app.core.tools.props
import dev.kair.app.core.tools.reqStr
import dev.kair.app.core.tools.schemaOf
import dev.kair.app.core.tools.str
import dev.kair.app.core.tools.strProp
import kotlinx.serialization.json.JsonObject

/**
 * `subagent` 工具：把一个任务委派给子智能体。
 *
 * 默认**等待它完成**并返回最终输出；`background=true` 时立刻返回「已启动」，最终输出
 * 稍后以 system note 回注父会话（与 `background_task` 同一条通道，只追加、不改写历史前缀）。
 *
 * 子智能体分三种类型（[SubagentType]）：`coding` 拥有父会话的全部工具，`search` 只保留
 * 只读工具（read / ls / grep / find 等），`browser` 只保留 `browser_*` 与 read / read_image，
 * 用来驱动会话内浏览器。`browser` **不负责起服务**：先由主会话把 dev server 跑起来，
 * 再把 URL 写进 prompt。浏览器是进程级单例，同类型子智能体跨父会话串行。
 *
 * 同一回合内发出多个 `subagent` 调用时，内核会并发执行它们（各自等自己的子智能体），
 * 可以真正并行；后台模式则把「等」换成「通知」。
 */
class SubagentTool(private val manager: SubagentManager) : Tool {
    override val name = "subagent"
    override val category = ToolCategory.EXECUTE
    override val promptSnippet =
        "Delegate a task to a subagent and wait for its final result, or run it in the background " +
            "(default timeout 3600s = one hour)"

    // 每个委派是独立会话，互不共享状态：同回合多个 subagent 是并行收益的主要来源。
    override val isParallelSafe = true
    override val description =
        "Run a task in a separate subagent session that shares the same workspace, then wait " +
            "for it to finish and return its final output. Choose the subagent `type`: \"coding\" " +
            "(default) inherits the full toolset and can edit files and run commands; \"search\" is " +
            "restricted to read-only tools (read / ls / grep / find) for locating files, symbols, or " +
            "usages without side effects; \"browser\" gets browser_* plus read / read_image to drive " +
            "the in-app dev browser. It cannot start servers: start your dev server first (for " +
            "example with background_task or container_shell) and pass the URL in the prompt. Only " +
            "one browser subagent runs at a time across sessions. To parallelize independent " +
            "subtasks, issue several subagent calls in one turn and they run concurrently. Real " +
            "tasks usually need at least one hour (3600s) — pass a larger `timeout` for longer work. " +
            "Use `model` to pick the model for this run (e.g. a cheaper one for light tasks). " +
            "Set `background=true` to start it and return at once: its final output then arrives " +
            "later as a system note — do not wait or poll for it."

    override val promptGuidelines = listOf(
        "Use `background=true` only for long subtasks you do not need in this turn. After starting " +
            "one, do NOT wait: end your turn or do work that does not depend on it. Never sleep, " +
            "tail or poll for it — its result arrives as a system note, like background_task.",
    )

    override val parameters = schemaOf(
        props(
            "prompt" to strProp("The task for the subagent to perform"),
            "name" to strProp("Short human-readable name for the subagent (optional)"),
            "type" to strProp(
                "Subagent capability: \"coding\" (default) has the full toolset and may modify files " +
                    "or run commands; \"search\" is limited to read-only tools (read / ls / grep / find) " +
                    "and should be used when you only need to locate files, symbols, or usages; " +
                    "\"browser\" drives the in-app browser (browser_* + read / read_image) and needs " +
                    "an already-running URL — start the dev server yourself first.",
            ),
            "timeout" to numProp(
                "Timeout in seconds (default $DEFAULT_TIMEOUT_SECONDS = one hour; 0 disables). " +
                    "Give real tasks at least one hour (3600) unless the work is genuinely small.",
            ),
            "model" to strProp(
                "Optional model id for this subagent run (e.g. a cheaper model for light tasks). " +
                    "Omit to use the configured subagent model or inherit the parent session's model.",
            ),
            "background" to boolProp(
                "Run in the background and return immediately (default false = wait inline). " +
                    "The final output then arrives later as a system note; do not wait or poll for it.",
            ),
        ),
        "prompt",
    )

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        val prompt = args.reqStr("prompt")
        val name = args.str("name") ?: "子智能体"
        val type = SubagentType.from(args.str("type"))
        val timeoutSec = subagentTimeoutSeconds(args.int("timeout"))
        val timeoutMillis = timeoutSec.takeIf { it > 0 }?.toLong()?.times(1000)
        val modelId = args.str("model")?.takeIf { it.isNotBlank() }
        // 后台模式立刻返回「已启动」：完成通知走 system note，不能再补第二个 tool result。
        if (args.bool("background") == true) {
            val started = manager.spawnBackground(ctx.sessionId, prompt, name, timeoutMillis, type, modelId)
            return ToolResult(started, isError = started.startsWith(SubagentManager.ERROR_PREFIX))
        }
        val output = manager.spawnAndWait(ctx.sessionId, prompt, name, timeoutMillis, type, modelId)
        return ToolResult(output, isError = output.startsWith(SubagentManager.ERROR_PREFIX))
    }

    companion object {
        /**
         * 默认超时一小时（U58 ③）：长任务（读大仓、跑测试、写多文件）是常态，
         * 5 分钟会把它们反复掐断，模型看到超时后往往改小范围重试而不是调大。
         * 只改子智能体 —— `container_shell` 的 300s 不动（那是单条命令的合理上界）。
         */
        const val DEFAULT_TIMEOUT_SECONDS = 3600
    }
}

/**
 * `timeout` 参数的解析：缺省取 [SubagentTool.DEFAULT_TIMEOUT_SECONDS]，显式值原样保留
 * （`0` = 不限时）。抽成纯函数供 JVM 用例直接判「缺省 / 不限时 / 显式」三态（U58 ③）。
 */
internal fun subagentTimeoutSeconds(raw: Int?): Int = raw ?: SubagentTool.DEFAULT_TIMEOUT_SECONDS
