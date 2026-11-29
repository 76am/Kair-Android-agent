package dev.kair.app.core.subagent

import dev.kair.app.core.agent.AgentAssembly
import dev.kair.app.core.agent.AgentSession
import dev.kair.app.core.agent.AgentSettings
import dev.kair.app.core.agent.Diagnostics
import dev.kair.app.core.agent.inputsOf
import dev.kair.app.core.ai.ProviderConfig
import dev.kair.app.core.tools.ToolRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 后台委派（`background=true`）的时序与投递保证：
 *
 * - 启动立刻返回，**不等**子智能体跑完；
 * - 完成 / 失败 / 被 kill 都以**一条** system note 回注父会话（不与 tool result 抢位）；
 * - 父会话在跑期间不算空闲（[SubagentManager.hasRunningBackground]），否则通知无处可投；
 * - 嵌套委派（父会话是子智能体）与超并发必须明确失败，不许白跑。
 */
class SubagentBackgroundTest {

    @Test
    fun `background returns at once and delivers one note`() = runBlocking {
        val workspace = Files.createTempDirectory("kair-subagent-bg").toFile()
        val delivered = CompletableDeferred<String>()
        val manager = SubagentManager(
            createSession = { id, ws, _, _, _ -> session(id, ws) },
            workspaceOf = { workspace },
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            isOpenSession = { true },
            deliver = { _, _, note -> delivered.complete(note) },
        )

        val started = manager.spawnBackground("parent", "do work", "t", null)

        assertTrue("启动必须立刻回执，实际：$started", started.startsWith("Started subagent "))
        assertTrue("回执要说明结果走 system note", started.contains("system note"))
        val id = started.removePrefix("Started subagent ").substringBefore(' ')
        assertTrue("记录必须标成后台委派", manager.agents.value.single { it.id == id }.background)

        val note = withTimeout(30_000) { delivered.await() }
        assertTrue("通知头部决定判重口径，实际：$note", note.startsWith(subagentNoteMarker(id)))
        // 没有传输层：子智能体必然失败，note 要如实写 failed 而不是 finished。
        assertTrue("失败要如实写进通知头部，实际：$note", note.startsWith("[subagent $id: failed]"))
        assertTrue("通知要说明这不是用户消息", note.contains("not a user message"))
    }

    @Test
    fun `the caller is not blocked until the subagent finishes`() = runBlocking {
        val workspace = Files.createTempDirectory("kair-subagent-bg").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val delivered = CompletableDeferred<String>()
        val manager = SubagentManager(
            createSession = { id, ws, _, _, _ ->
                entered.countDown()
                release.await()
                session(id, ws)
            },
            workspaceOf = { workspace },
            scope = scope,
            isOpenSession = { true },
            deliver = { _, _, note -> delivered.complete(note) },
        )

        try {
            val started = manager.spawnBackground("parent", "long work", "t", null)
            assertTrue(started.startsWith("Started subagent "))
            assertTrue("子智能体应已起跑", entered.await(10, TimeUnit.SECONDS))
            assertFalse("没跑完就不许投递", delivered.isCompleted)
            assertTrue("后台子智能体在跑，会话不得判空闲", manager.hasRunningBackground("parent"))

            release.countDown()
            withTimeout(30_000) { delivered.await() }
            awaitBackgroundIdle(manager)
            assertFalse("收尾后归属必须摘掉", manager.hasRunningBackground("parent"))
        } finally {
            release.countDown()
            scope.cancel()
        }
    }

    @Test
    fun `a killed background subagent still reports back`() = runBlocking {
        val workspace = Files.createTempDirectory("kair-subagent-bg").toFile()
        val delivered = CompletableDeferred<String>()
        lateinit var manager: SubagentManager
        manager = SubagentManager(
            createSession = { id, ws, _, _, _ ->
                // 复现「记录已发布、session 尚未登记」的窗口：这一拍点终止。
                manager.kill(id)
                session(id, ws)
            },
            workspaceOf = { workspace },
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            isOpenSession = { true },
            deliver = { _, _, note -> delivered.complete(note) },
        )

        manager.spawnBackground("parent", "do work", "t", null)

        val note = withTimeout(30_000) { delivered.await() }
        assertTrue("终止也要回注一条通知，实际：$note", note.startsWith("[subagent ") && note.contains("stopped by user]"))
    }

    @Test
    fun `a nested parent is rejected instead of running silently`() = runBlocking {
        val workspace = Files.createTempDirectory("kair-subagent-bg").toFile()
        var delivered = false
        val manager = SubagentManager(
            createSession = { id, ws, _, _, _ -> session(id, ws) },
            workspaceOf = { workspace },
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            // 子智能体会话不在会话注册表里：宿主查不到，等价于「不是普通会话」。
            isOpenSession = { false },
            deliver = { _, _, _ -> delivered = true },
        )

        val result = manager.spawnBackground("subagent-parent", "do work", "t", null)

        assertTrue("必须明确失败，实际：$result", result.startsWith(SubagentManager.ERROR_PREFIX))
        assertTrue("文案要指明只能开在普通会话里，实际：$result", result.contains("normal coding session"))
        assertFalse("失败路径不得发布记录", manager.agents.value.isNotEmpty())
        assertFalse(delivered)
    }

    @Test
    fun `per-session background slots are bounded`() = runBlocking {
        val workspace = Files.createTempDirectory("kair-subagent-bg").toFile()
        val release = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val manager = SubagentManager(
            createSession = { id, ws, _, _, _ ->
                entered.countDown()
                release.await()
                session(id, ws)
            },
            workspaceOf = { workspace },
            scope = scope,
            isOpenSession = { true },
            deliver = { _, _, _ -> },
            maxBackground = 1,
        )

        try {
            assertTrue(manager.spawnBackground("parent", "first", "a", null).startsWith("Started subagent "))
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            val second = manager.spawnBackground("parent", "second", "b", null)
            assertTrue("超上限必须明确失败，实际：$second", second.startsWith(SubagentManager.ERROR_PREFIX))
            assertTrue("文案要说清上限，实际：$second", second.contains("Too many background subagents"))
        } finally {
            release.countDown()
            scope.cancel()
        }
    }

    /** 后台归属在 job 的 finally 里摘除，与投递之间有一拍窗口：等它收敛再断言。 */
    private suspend fun awaitBackgroundIdle(manager: SubagentManager) {
        repeat(50) {
            if (!manager.hasRunningBackground("parent")) return
            delay(20)
        }
        assertFalse("后台归属应在一秒内摘掉", manager.hasRunningBackground("parent"))
    }

    /** 最小可跑会话：没有注册传输层，`prompt` 必然以失败收尾，足够区分「跑过 / 没跑」。 */
    private fun session(id: String, workspace: File) = AgentSession(
        diagnostics = Diagnostics(),
        id = id,
        workspace = workspace,
        tools = ToolRegistry(),
        inputsProvider = {
            inputsOf(
                assembly = AgentAssembly(AgentSettings(model = "test-model", systemPrompt = "")),
                config = ProviderConfig("test-provider", "no-such-transport", "https://example.test/v1", ""),
            )
        },
    )
}
