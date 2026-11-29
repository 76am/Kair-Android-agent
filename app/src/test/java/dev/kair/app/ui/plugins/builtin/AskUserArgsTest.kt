package dev.kair.app.ui.plugins.builtin

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** `ask_user` 入参解析：多问形状、旧单问形状，以及模型常见的 `questions` 数组误用。 */
class AskUserArgsTest {

    private fun parse(json: String) = parseAskUserArgs(Json.parseToJsonElement(json).jsonObject)

    @Test
    fun `reads the legacy single question shape`() {
        val args = parse("""{"question":"继续吗？","options":["继续","停"]}""")

        assertEquals(
            listOf(AskUserQuestion("继续吗？", listOf("继续", "停"))),
            args.questions,
        )
    }

    @Test
    fun `reads multiple questions in order`() {
        val args = parse(
            """{"questions":[
                {"question":"第一问","options":["A","B"]},
                {"question":"第二问"}
            ]}""",
        )

        assertEquals(
            listOf(
                AskUserQuestion("第一问", listOf("A", "B")),
                AskUserQuestion("第二问", emptyList()),
            ),
            args.questions,
        )
    }

    @Test
    fun `repairs the claude style questions array`() {
        val args = parse(
            """{"questions":[{"question":"本地做吗？","options":[
                {"item":"接过来","recommended":true},
                {"item":"只接代码","recommended":false}]}]}""",
        )

        assertEquals(
            listOf(AskUserQuestion("本地做吗？", listOf("接过来", "只接代码"))),
            args.questions,
        )
    }

    @Test
    fun `skips blank questions and unknown option shapes`() {
        val args = parse(
            """{"questions":[
                {"question":"   ","options":["X"]},
                {"question":"第一问","options":[{"label":"A"},{"nope":1},"B"]}
            ]}""",
        )

        assertEquals(listOf(AskUserQuestion("第一问", listOf("A", "B"))), args.questions)
    }

    @Test
    fun `accepts a single object questions payload`() {
        val args = parse("""{"questions":{"question":"只有一个","options":["好"]}}""")

        assertEquals(listOf(AskUserQuestion("只有一个", listOf("好"))), args.questions)
    }

    @Test
    fun `caps the number of questions at four`() {
        val args = parse(
            """{"questions":[{"question":"1"},{"question":"2"},{"question":"3"},
                {"question":"4"},{"question":"5"}]}""",
        )

        assertEquals(4, args.questions.size)
    }

    @Test
    fun `missing question yields no questions for the caller to reject`() {
        val args = parse("""{"questions":[{"options":["A"]}]}""")

        assertTrue(args.questions.isEmpty())
    }

    @Test
    fun `formats a single answer as plain text`() {
        val questions = listOf(AskUserQuestion("继续吗？", emptyList()))

        assertEquals("继续", formatAskAnswers(questions, listOf("继续")))
    }

    @Test
    fun `formats multiple answers as q a blocks`() {
        val questions = listOf(AskUserQuestion("Q1", emptyList()), AskUserQuestion("Q2", emptyList()))

        assertEquals(
            "Q: Q1\nA: a1\n\nQ: Q2\nA: a2",
            formatAskAnswers(questions, listOf("a1", "a2")),
        )
    }
}
