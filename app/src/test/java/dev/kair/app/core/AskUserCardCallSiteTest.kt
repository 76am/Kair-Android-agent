package dev.kair.app.core

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 提问卡片入参口径守卫：`AskUserCard` 的第二个参数是**截止时刻**（epoch millis），
 * 不是「还剩多少秒」。
 *
 * 存在的理由是一次真实回归：子智能体详情页把 `AskUserGate.timeoutSeconds`（900）当成
 * deadline 传了进去，`remainingSecondsOf(900, now)` 恒为负 → 卡片永远显示「0:00」，
 * 而编译期不会报错（都是 Long）。这类「改了签名、漏改调用方」的错误只能靠源码扫描兜。
 *
 * 判定：`app/src/main/java` 下所有 `AskUserCard(` 调用点中，第二个实参不得出现 `timeoutSeconds`。
 * 新增调用点时同样适用（规则与文件位置无关）。
 */
class AskUserCardCallSiteTest {

    @Test
    fun `ask user card callers pass a deadline, not remaining seconds`() {
        val dir = repoRoot().resolve("app/src/main/java")
        assertTrue("找不到 ui 源码目录：$dir", dir.isDirectory)
        val offenders = buildList {
            dir.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
                file.readLines().forEachIndexed { i, line ->
                    val call = line.indexOf("AskUserCard(")
                    if (call < 0) return@forEachIndexed
                    // 取调用起始后、右括号前的实参文本（本仓调用点都不跨行折实参）。
                    val args = line.substring(call).substringBefore(')')
                    val second = args.split(',').getOrNull(1)?.trim().orEmpty()
                    if (second.contains("timeoutSeconds")) {
                        add("${file.path}:${i + 1} 第二实参=$second")
                    }
                }
            }
        }
        assertTrue(
            buildString {
                appendLine("以下 AskUserCard 调用点把「秒数」当「截止时刻」传（会恒显示 0:00）：")
                offenders.forEach { appendLine("  $it") }
                append("第二实参应为闸门的 deadlineMillis（如 gate.deadlines[ownerSessionId]），没有截止时刻就传 null。")
            },
            offenders.isEmpty(),
        )
    }

    private fun repoRoot(): File {
        var dir: File? = File(".").absoluteFile
        while (dir != null) {
            if (File(dir, "docs").isDirectory && File(dir, "app").exists()) return dir
            dir = dir.parentFile
        }
        error("找不到仓库根（须含 docs/ 与 app/）")
    }
}
