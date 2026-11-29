package dev.kair.app.core.subagent

import kotlinx.serialization.Serializable

/** Tracked status of a spawned subagent session, mirroring pi-web's session tracking. */
@Serializable
data class SubagentInfo(
    val id: String,
    val parentId: String?,
    val name: String,
    val prompt: String,
    /** "working" | "idle" | "error" */
    val status: String,
    val startedAt: Long,
    val updatedAt: Long,
    val error: String? = null,
    /** 后台委派：结果以 system note 回注父会话，而不是作为工具返回值（`SubagentManager.spawnBackground`）。 */
    val background: Boolean = false,
)

/**
 * 子智能体类型：
 * - [CODING] 继承父会话**全部**工具，可读写文件、跑命令（默认，保持既有行为）；
 * - [SEARCH] 只保留**只读**工具（read / ls / grep / find 等），适合检索定位而不改动任何东西；
 * - [BROWSER] 只保留 `browser_*` 与 read / read_image，用于驱动会话内浏览器。浏览器是
 *   进程级单例（一个 WebView），所以同类型子智能体在**全局**串行：跨父会话排队，等太久
 *   明确失败，见 `SubagentManager.spawnAndWait`。
 */
enum class SubagentType {
    CODING,
    SEARCH,
    BROWSER;

    companion object {
        /** 解析 `subagent` 工具传入的 `type`（大小写不敏感）；未知 / 缺省一律回退 [CODING]。 */
        fun from(value: String?): SubagentType = when (value?.trim()?.lowercase()) {
            "search" -> SEARCH
            "browser" -> BROWSER
            else -> CODING
        }
    }
}
