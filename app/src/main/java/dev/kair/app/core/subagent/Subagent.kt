package dev.kair.app.core.subagent

import dev.kair.app.core.agent.AgentSession
import dev.kair.app.core.agent.SessionAbortedException
import dev.kair.app.core.ai.RequestCapture
import dev.kair.app.core.model.Role
import dev.kair.app.core.model.newId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Spawns and tracks child agent sessions. This is the Android analogue of
 * pi-web's `spawn_session` / `spawn_subsession` session tools.
 *
 * 委派式语义：调用方 [spawnAndWait] 会**阻塞等待**子智能体跑完并拿到它的最终输出；
 * [spawnBackground] 则立刻返回，结果稍后以 system note 回注父会话。面板可查看历史与 kill。
 */
class SubagentManager(
    /**
     * 创建子智能体会话。`parentSessionId` 是发起委派的会话（嵌套委派时是上级子智能体），
     * 宿主据此让子智能体继承父会话的模型 / 上下文窗口 / 工具可见性。
     */
    private val createSession: (id: String, workspace: File, type: SubagentType, parentSessionId: String?, modelId: String?) -> AgentSession,
    /**
     * 解析**发起委派的会话**的工作区：宿主按会话 id 反查该会话自己的工作区。
     * 因此子智能体继承的是**触发它的那个会话**的工作区，而不是全局「最近打开的会话」
     * —— 多会话并发时后者会把 A 会话发起的子智能体落到 B 会话的工作区。
     *
     * **拿不到就返回 null**：本类不做任何「取不到回退全局」的兜底，直接让这次委派失败
     * （`AGENTS.md` §10.4）。回退到一个「最近活跃工作区」正是「写进上一个项目」的入口，
     * 而子智能体的产出会直接写文件，错了不可恢复。
     */
    private val workspaceOf: (sessionId: String?) -> File?,
    /**
     * `browser` 子智能体的排队上限。浏览器是进程级单例（`BrowserHost` 只有一个 WebView），
     * 同一时刻只允许一个子智能体驱动它；等超过这个时长就明确失败，不无限挂起。
     * 生产用默认值，测试注入短值以毫秒级验证串行与超时。
     */
    private val browserLockWaitMillis: Long = BROWSER_LOCK_WAIT_MS,
    /** browser 子智能体的进 / 出闸门：跑时由 agent 接管，跑完把页面交还用户并关掉。 */
    private val browserGate: BrowserRunGate = BrowserRunGate(),
    /**
     * 后台子智能体的执行作用域（宿主的应用作用域）：必须活在**调用方回合之外** ——
     * 父回合结束后它还要继续跑，结果以 system note 回注。
     */
    private val scope: CoroutineScope,
    /** 该 id 是否是仍开着的普通会话。子智能体会话不在注册表里，所以嵌套委派不允许开后台。 */
    private val isOpenSession: (String) -> Boolean,
    /** 投递完成通知（父会话 id, 子智能体 id, 正文）；父会话已关闭时由宿主直接丢弃。 */
    private val deliver: suspend (parentId: String, subagentId: String, note: String) -> Unit,
    /** 同一父会话同时允许的后台子智能体数（对齐 `background_task` 的并发闸）。 */
    private val maxBackground: Int = MAX_BACKGROUND,
) {
    private val _agents = MutableStateFlow<List<SubagentInfo>>(emptyList())
    val agents: StateFlow<List<SubagentInfo>> = _agents.asStateFlow()

    /**
     * 任务条目：生命周期（会话实例 + 阶段）在这里，[SubagentInfo] 只是**展示投影**（U45）。
     *
     * 之前是「展示状态兼任生命周期判据」，两头都出错：`kill` 立刻把 status 写成 `error`，
     * 回收便按 `status != "working"` 把它当成已完成丢掉（那一刻本轮可能还在收尾）；
     * 而 `createSession` 抛错留下的 `working` 记录**没有会话实例**，按会话表计数永远
     * 算不出超额 —— 清不掉。
     */
    private val tasks = ConcurrentHashMap<String, SubagentTask>()

    /**
     * 后台任务的执行 Job，键同 [tasks]；同时与 [backgroundParents] 一起构成
     * 「父会话 → 后台子智能体」归属表。job 结束（含失败 / 被 kill）时在 finally 里摘除。
     */
    private val backgroundJobs = ConcurrentHashMap<String, Job>()

    /** 后台任务 id → 发起委派的父会话 id（[hasRunningBackground] 的判据）。 */
    private val backgroundParents = ConcurrentHashMap<String, String>()

    /**
     * 任务阶段。
     *
     * **只有 [Finished] 参与判据**（回收 + 「谁还持有会话」都只看它）；[Starting] / [Running] 是
     * 给读代码的人标明位置用的，没有任何一个消费者按它分流。所以这里**不要**再加「看起来该有」
     * 的中间态（B 审实测：曾经有一个 `Cancelling`，删掉它 0 条用例变红 —— 它与 `Running` 行为
     * 完全等价，只是多一个没人读的写法）。真需要区分「已请求终止 / 收尾中」时，先让
     * `AgentSession.abort()` 返回可等待的收尾句柄（见交接 §8），再让状态有行为。
     */
    private enum class Phase {
        /** 记录已发布，会话实例还没登记（解析工作区 / `createSession` 进行中）。 */
        Starting,

        /** 会话已登记，回合在跑（含「已请求终止、本轮还在收尾」那段时间）。 */
        Running,

        /** 本轮已结束，条目可被回收。**只由** [runTask] 的 `finally` 置位。 */
        Finished,
    }

    private class SubagentTask(val id: String) {
        @Volatile
        var session: AgentSession? = null

        @Volatile
        var phase: Phase = Phase.Starting
    }

    /**
     * 已请求终止的子智能体 id。
     *
     * 记录（[SubagentInfo]）在 session 登记之前就已发布，用户可能在这个窗口点「终止」：
     * 那时 [AgentSession.abort] 还找不到 Job，只留下一个会被 `prompt()` 开头清掉的标记。
     * 这里保留「已请求终止」本身，让 [spawnAndWait] 在启动回合前检查并直接收尾。
     */
    private val killed = ConcurrentHashMap.newKeySet<String>()

    /**
     * `browser` 子智能体的全局串行锁：一个进程只有一个 WebView，两个会话同时驱动会互相
     * 点对方页面 / 抢同一个 URL。锁在 [spawnAndWait] 里跨父会话生效，任务结束时释放。
     */
    private val browserLock = Mutex()

    /**
     * 解析本次委派使用的工作区：优先取**上级子智能体**（嵌套委派）自己的工作区，
     * 否则交由宿主的 [workspaceOf] 按父会话 id 反查。
     */
    private fun resolveWorkspace(parentId: String?): File? =
        parentId?.let { tasks[it]?.session?.workspace } ?: workspaceOf(parentId)

    /**
     * 跑一个子智能体任务并等它结束，返回它的最终输出。
     *
     * - [timeoutMillis] 为 null 表示不限时；超时会中止子智能体并返回错误文本。
     * - [type] 决定子智能体拿到的工具集（见 [SubagentType]）。
     * - 上层协程被取消（用户点停止 / 会话 abort）时，先 abort 子智能体再把取消向上抛，
     *   不吞掉 CancellationException —— 否则父会话的中断收尾会被破坏。
     * - [modelId] 指定本次子智能体用的模型（null = 按设置项 / 父会话解析，见
     *   `SessionAssembly.subagentModel`；容器上的同名成员只是委托）。典型用途：整理记忆这类低难度任务用便宜模型。
     * - 返回文本以 [ERROR_PREFIX] 开头即表示失败（子智能体报错 / 超时 / 无输出）。
     * - 请求缓冲不在收尾时清空：子智能体的失败请求按「只留最近 2 条」保留到
     *   `remove` / `prune`，供「请求诊断」面板回溯；总量由 `RequestCapture` 的全局
     *   预算兜底，不会随委派次数无限增长。
     */
    suspend fun spawnAndWait(
        parentId: String?,
        prompt: String,
        name: String,
        timeoutMillis: Long?,
        type: SubagentType = SubagentType.CODING,
        modelId: String? = null,
    ): String {
        val id = newId()
        publish(id, parentId, prompt, name)
        return runTask(id, parentId, prompt, timeoutMillis, type, modelId)
    }

    /**
     * 后台委派：立刻返回「已启动」，最终输出以 system note 回注父会话（与 `background_task`
     * 同一条通道）。父回合结束后它继续跑；用户点停止只停回合，不杀后台子智能体。
     *
     * 失败一律返回以 [ERROR_PREFIX] 开头的文本：父会话不是普通会话（嵌套委派）、
     * 超过每会话并发上限。
     */
    fun spawnBackground(
        parentId: String?,
        prompt: String,
        name: String,
        timeoutMillis: Long?,
        type: SubagentType = SubagentType.CODING,
        modelId: String? = null,
    ): String {
        // 子智能体会话收不到通知（它不在会话注册表里），嵌套开后台等于白跑 —— 明确失败。
        if (parentId == null || !isOpenSession(parentId)) return "$ERROR_PREFIX $BG_ERR_NOT_SESSION"
        val id = newId()
        // 占槽与上限判定同一步：两个并发调用不能同时挤过 [maxBackground]。
        val admitted = synchronized(backgroundParents) {
            if (backgroundParents.values.count { it == parentId } >= maxBackground) {
                false
            } else {
                backgroundParents[id] = parentId
                true
            }
        }
        if (!admitted) return "$ERROR_PREFIX ${BG_ERR_LIMIT.format(maxBackground)}"
        publish(id, parentId, prompt, name, background = true)
        backgroundJobs[id] = scope.launch {
            try {
                val output = runTask(id, parentId, prompt, timeoutMillis, type, modelId)
                deliver(parentId, id, subagentNote(id, name, prompt, output, writeOutput(id, output)))
            } finally {
                // 先摘归属再摘 job：`hasRunningBackground` 只有在通知投递完才转 false，
                // 父会话在这之前不会被判空闲淘汰（淘汰后通知就没人收了）。
                backgroundParents.remove(id)
                backgroundJobs.remove(id)
            }
        }
        return subagentStartedText(id, type, timeoutMillis)
    }

    /** 该会话是否还有后台子智能体在跑（含通知投递中）：有则不判空闲，避免会话被淘汰后通知无处投。 */
    fun hasRunningBackground(parentSessionId: String): Boolean =
        backgroundParents.containsValue(parentSessionId)

    /** 全文落盘（note 只带尾部）；写不进去就只靠尾部，返回 null。 */
    private fun writeOutput(id: String, output: String): String? {
        val workspace = sessionOf(id)?.workspace ?: return null
        return runCatching {
            val dir = File(workspace, SUBAGENT_OUTPUT_DIR).apply { mkdirs() }
            File(dir, "$id.md").writeText(output)
            "$SUBAGENT_OUTPUT_DIR/$id.md"
        }.getOrNull()
    }

    /** 发布记录（面板立即可见）并裁剪历史；会话实例由 [runTask] 登记。 */
    private fun publish(id: String, parentId: String?, prompt: String, name: String, background: Boolean = false) {
        val now = System.currentTimeMillis()
        val info = SubagentInfo(id, parentId, name.trim().ifBlank { "子智能体" }, prompt, "working", now, now, background = background)
        tasks[id] = SubagentTask(id)
        _agents.update { it + info }
        // 每新增一个子智能体就裁剪一次：超出上限时丢弃最旧的**已结束**条目及其
        // session 对象（含完整消息历史），避免长会话里堆积大量闲置会话造成内存增长。
        pruneHistory()
    }

    private suspend fun runTask(
        id: String,
        parentId: String?,
        prompt: String,
        timeoutMillis: Long?,
        type: SubagentType,
        modelId: String?,
    ): String {
        // 任务条目由 publish 创建并登记（两条入口都在调本函数前 publish 过），这里取回本地引用：
        // 生命周期判据只认 tasks 表里的这份条目，不另存一份游离的会话 / 阶段。
        val task = tasks.getValue(id)
        fun finish(status: String, error: String?) =
            patch(id) { it.copy(status = status, error = error, updatedAt = System.currentTimeMillis()) }

        // 是否真的拿到了浏览器锁：只有拿到的那次才允许解锁（排队超时的那次不碰锁）。
        var browserLocked = false
        return try {
            // 工作区解析不到就失败，**绝不回退**「最近活跃工作区」：子智能体的读写会落进别人的项目。
            val workspace = resolveWorkspace(parentId) ?: run {
                finish("error", "no workspace")
                return "$ERROR_PREFIX no workspace: the delegating session is not open. Open a session and retry."
            }
            // 浏览器是进程级单例：跨父会话排队。等太久就明确失败，别让父回合无限挂起。
            if (type == SubagentType.BROWSER) {
                browserLocked = withTimeoutOrNull(browserLockWaitMillis) { browserLock.lock() } != null
                if (!browserLocked) {
                    finish("error", "browser busy")
                    return "$ERROR_PREFIX the browser is busy in another session (waited " +
                        "${browserLockWaitMillis / 1000}s). Retry after that browser subagent finishes; " +
                        "only one browser subagent can run at a time."
                }
                browserGate.enter()
            }
            // 启动阶段的任何异常都不能漏给调用方：父回合会因此直接崩，而留下的 `working`
            // 记录没有会话实例，按会话表计数永远算不出超额（U45 的 V1/V2）。下面这个 try 必须
            // 同时覆盖工作区解析与 createSession —— 别把它们挪到 try 之外。
            val session = createSession(id, workspace, type, parentId, modelId)
            task.session = session
            task.phase = Phase.Running

            // 登记 session 之前就已收到「终止」（面板点击或父会话关闭）：不再启动回合。
            if (id in killed) {
                finish("error", "killed")
                return "$ERROR_PREFIX stopped by user."
            }

            if (timeoutMillis != null) withTimeout(timeoutMillis) { session.prompt(prompt) } else session.prompt(prompt)
            val err = session.messages.value.lastOrNull()?.takeIf { it.isError }?.errorMessage
            if (err != null) {
                finish("error", err)
                "$ERROR_PREFIX $err"
            } else {
                finish("idle", null)
                finalOutput(session)
            }
        } catch (e: SessionAbortedException) {
            // 用户从面板「终止」：只让本次委派失败，不取消父回合。
            finish("error", "killed")
            "$ERROR_PREFIX stopped by user."
        } catch (e: TimeoutCancellationException) {
            task.session?.abort()
            finish("error", "timeout")
            "$ERROR_PREFIX timed out after ${(timeoutMillis ?: 0) / 1000}s and was stopped. " +
                "Retry with a larger `timeout` (seconds), or 0 for no limit."
        } catch (e: CancellationException) {
            task.session?.abort()
            finish("error", "cancelled")
            throw e
        } catch (e: Exception) {
            finish("error", e.message)
            "$ERROR_PREFIX ${e.message ?: e.javaClass.simpleName}"
        } finally {
            // 先关页再放锁：下一个排队的 browser 子智能体拿到锁时，浏览器是干净的。
            if (browserLocked) {
                browserGate.exit()
                browserLock.unlock()
            }
            // 本次委派已收尾：不再需要「已请求终止」标记。请求缓冲不在这里清，
            // 保留规则见 spawnAndWait 的 KDoc。
            killed.remove(id)
            // 本轮到此结束（调用方已拿到结果），条目可以被回收。这是**唯一**把条目置为
            // 可回收状态的地方：被请求终止的任务在此之前一直是 Running，回收必须让开。
            task.phase = Phase.Finished
        }
    }

    fun kill(id: String) {
        // 先登记终止意图，再尝试中止：记录可能已发布而 session 尚未登记（见 [killed]）。
        killed.add(id)
        // **不动阶段**：`abort()` 只是把取消递进去，本轮的结束仍只由 [runTask] 的 `finally`
        // 判定。这里若顺手把阶段标成「已完成」式的终态，回收就会把还在收尾的任务丢掉（U45）；
        // 而标成任何「非 Running」的中间态都不会有任何消费者看见（见 [Phase] 的注释）。
        tasks[id]?.session?.abort()
        patch(id) { it.copy(status = "error", error = "killed", updatedAt = System.currentTimeMillis()) }
    }

    fun sessionOf(id: String): AgentSession? = tasks[id]?.session

    /**
     * 当前仍持有会话实例的子智能体（U50：附件回收的额外引用来源）。
     *
     * 语义是「**仍持有** `AgentSession`」而不是「仍在运行」：回合结束后实例还留在表里供面板
     * 回看历史，那段时间它的消息仍引用着图片；把已结束的排除掉，回收就会把仍在被引用的本体
     * 当孤儿删掉（用户看到的是图片变「不可用」，没有报错）。实例只在记录被回收
     * （[pruneHistory] / [remove] / [clear]）时才释放。
     */
    fun liveSessions(): List<AgentSession> = tasks.values.mapNotNull { it.session }

    /**
     * 终止某个父会话派生出的**全部**子智能体（含嵌套委派）。
     *
     * 父会话被关闭 / 删除时必须调用：否则子智能体继续跑，它的审批 ownerSessionId
     * 指向一个已不存在的会话，卡片永远不显示，只能等超时。
     */
    fun abortChildrenOf(parentSessionId: String) {
        val ids = _agents.value
            .filter { rootSessionOf(it.id) == parentSessionId }
            .map { it.id }
        ids.forEach { id ->
            killed.add(id)
            // 同 [kill]：只递取消，不动阶段 —— 本轮的结束只由 `runTask` 的 `finally` 判定。
            tasks[id]?.session?.abort()
            patch(id) {
                it.copy(status = "error", error = "parent session closed", updatedAt = System.currentTimeMillis())
            }
        }
    }

    /** 按 id 查子智能体记录；不是子智能体时返回 null。 */
    fun info(id: String): SubagentInfo? = _agents.value.firstOrNull { it.id == id }

    /**
     * 从子智能体 [subagentId] 沿 [SubagentInfo.parentId] 向上找到**顶层会话 id**。
     * 嵌套委派（子智能体再派生子智能体）会一路走到最外层；不是子智能体 / 没有父会话
     * 时返回 null。审批卡片据此显示在父会话而不是子会话里。
     */
    fun rootSessionOf(subagentId: String): String? = rootSessionOf(_agents.value, subagentId)

    fun lastText(id: String): String? = tasks[id]?.session?.messages?.value?.lastOrNull()?.text

    fun clear() {
        // 后台任务的会话也在 tasks 里，abort 之外还要收 Job：它的 finally 会摘归属表。
        backgroundJobs.values.forEach { it.cancel() }
        backgroundJobs.clear()
        backgroundParents.clear()
        tasks.keys.forEach { RequestCapture.clear(it) }
        tasks.values.forEach { it.session?.abort() }
        tasks.clear()
        killed.clear()
        _agents.value = emptyList()
    }

    /**
     * 移除单条子智能体记录（连同其 session 对象与消息历史）。
     * 面板的逐条「清除」入口：运行中的应先 kill（活跃条目只显示「终止」），
     * 这里对任何状态都兜底先中止再移除，避免留下孤儿会话。
     */
    fun remove(id: String) {
        // 与 [kill] 同理：记录可能已发布而 session 尚未登记，标记终止避免回合照常启动。
        killed.add(id)
        tasks.remove(id)?.session?.abort()
        RequestCapture.clear(id)
        _agents.update { list -> list.filterNot { it.id == id } }
    }

    /**
     * 修剪历史：保留最近 [MAX_HISTORY] 个任务条目。
     *
     * 计数按**任务表**而不是会话表：启动就失败、`createSession` 抛错的条目没有会话实例，
     * 按会话表算永远算不出超额，那些记录会无限增长（U45 的 V2）。
     *
     * 只回收 [Phase.Finished] 的条目：`Starting` / `Running` 都还在产生引用或收尾，提前丢掉会把
     * 仍在跑的任务从面板抹掉。展示用的 `SubagentInfo.status` 不再参与判据 ——
     * `kill` 写的 `error` 只是文案，不代表执行结束。
     */
    private fun pruneHistory() {
        val excess = tasks.size - MAX_HISTORY
        if (excess <= 0) return
        val stale = _agents.value
            .filter { info -> tasks[info.id]?.phase == Phase.Finished }
            .take(excess)
        stale.forEach { info ->
            tasks.remove(info.id)
            RequestCapture.clear(info.id)
            _agents.update { list -> list.filterNot { it.id == info.id } }
        }
    }

    /** 子智能体的最终输出：最后一条有内容的 assistant 文本。 */
    private fun finalOutput(session: AgentSession): String =
        session.messages.value
            .lastOrNull { it.role == Role.ASSISTANT && it.text.isNotBlank() }
            ?.text?.trim()
            .takeUnless { it.isNullOrBlank() }
            ?: "(subagent produced no output)"

    private fun patch(id: String, transform: (SubagentInfo) -> SubagentInfo) {
        _agents.update { list -> list.map { if (it.id == id) transform(it) else it } }
    }

    companion object {
        /** 失败文本前缀：`subagent` 工具据此把结果标记为 error 交回模型。 */
        const val ERROR_PREFIX = "Subagent failed:"

        /** 保留的子智能体历史上限：超出后丢弃最旧的已完成会话，避免内存无限增长。 */
        const val MAX_HISTORY = 50

        /**
         * `browser` 子智能体排队上限（10 分钟）。浏览器只有一个 WebView，必须串行；
         * 等这么久还没轮到，说明前一个任务卡住了，明确失败比让父回合无限挂起更好。
         */
        const val BROWSER_LOCK_WAIT_MS = 10 * 60 * 1000L

        /** 同一父会话同时允许的后台子智能体数：每个都是完整 agent 循环，不设闸会一次打爆进程。 */
        const val MAX_BACKGROUND = 2

        /** 后台委派失败文案（英文，面向模型；AGENTS.md §4）。 */
        const val BG_ERR_NOT_SESSION =
            "Background subagents are only available in a normal coding session, not in a subagent session."
        const val BG_ERR_LIMIT =
            "Too many background subagents are running in this session (limit %d). " +
                "Wait for one to finish, or stop one in the subagents panel."

        /**
         * [rootSessionOf] 的纯函数版本：沿 parentId 走到最外层会话。
         * 顺手用 [seen] 防御异常数据造成的环，避免死循环。
         */
        internal fun rootSessionOf(agents: List<SubagentInfo>, subagentId: String): String? {
            val byId = agents.associateBy { it.id }
            var current = byId[subagentId] ?: return null
            val seen = mutableSetOf(current.id)
            while (true) {
                val parent = current.parentId ?: return null
                val parentAgent = byId[parent] ?: return parent
                if (!seen.add(parent)) return parent
                current = parentAgent
            }
        }
    }
}
