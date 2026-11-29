package dev.kair.app.app

import android.content.Context
import dev.kair.app.core.agent.AgentSession
import dev.kair.app.core.subagent.SubagentManager
import dev.kair.app.core.subagent.SubagentType
import dev.kair.app.ui.browser.browserRunGate
import java.io.File

/**
 * 子智能体管理器的装配（从 `AppContainer` 搬出来，容器只留一行调用）。
 *
 * 工作区按**发起委派的会话**反查注册表：解析不到就返回 null 让管理器失败，**不回退**
 * 「最近活跃工作区」（那会让 A 会话的委派落进 B 的项目里）。
 *
 * 后台模式额外需要三件宿主能力：
 * - [AppContainer.scope]：后台子智能体必须活在回合之外；
 * - `isOpenSession`：父会话必须是注册表里的普通会话（子智能体会话收不到通知）；
 * - `deliver`：完成通知按 note 通道回注父会话。
 */
internal fun subagentsOf(
    container: AppContainer,
    createSession: (String, File, SubagentType, String?, String?) -> AgentSession,
    appContext: Context?,
): SubagentManager = SubagentManager(
    createSession = createSession,
    workspaceOf = { id -> id?.let { container.sessions.get(it)?.workspace } },
    // 闸门回调只用于运行期；这里拿可空上下文（JVM 测试为 null），不能碰容器上 fail-fast 的 appContext。
    browserGate = browserRunGate(appContext),
    scope = container.scope,
    isOpenSession = { id -> container.sessions.get(id) != null },
    deliver = { parentId, id, note ->
        // 投递前现查一次：从子智能体结束到把通知交出去之间，父会话可能已被关闭。
        deliverSubagentNote({ container.sessions.get(parentId) }, id, note)
    },
)
