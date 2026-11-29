package dev.kair.app.core.agent

import dev.kair.app.core.model.ChatMessage
import dev.kair.app.core.model.Part
import dev.kair.app.core.model.Role
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * 请求期图片预算（U123）：老会话里已经躺着几张 5.7MB 的截图时，必须还能发出下一条消息。
 *
 * 钉三件事：最近一张图永远保留；较早的图累计超预算后被换成占位文本；没超预算时
 * **原对象原样返回**（不复制、不换手，缓存前缀与观测器都不受影响）。
 */
class ImageRequestBudgetTest {

    private fun imageMessage(label: String, sizeBytes: Long) = ChatMessage(
        role = Role.USER,
        parts = listOf(
            Part.Text(label),
            Part.Image(base64 = "B".repeat((sizeBytes * 4 / 3).toInt()), mediaType = "image/png"),
        ),
    )

    private fun sizeOf(image: Part.Image): Long = image.base64!!.length.toLong() * 3 / 4

    private fun imagesOf(messages: List<ChatMessage>): Int = messages.sumOf { it.images.size }

    private fun textsOf(messages: List<ChatMessage>): List<String> =
        messages.flatMap { m -> m.parts.filterIsInstance<Part.Text>().map { it.text } }

    @Test
    fun `messages without images come back untouched`() {
        val messages = listOf(
            ChatMessage(role = Role.USER, parts = listOf(Part.Text("hi"))),
            ChatMessage(role = Role.ASSISTANT, parts = listOf(Part.Text("yo"))),
        )
        val fitted = ImageRequestBudget.fit(messages, ::sizeOf)
        assertEquals(0, fitted.droppedImages)
        assertSame("无图路径必须原对象返回", messages, fitted.messages)
    }

    @Test
    fun `images inside the budget are kept verbatim`() {
        val messages = listOf(imageMessage("a", 400_000), imageMessage("b", 400_000))
        val fitted = ImageRequestBudget.fit(messages, ::sizeOf)
        assertEquals("预算内一张都不该丢", 0, fitted.droppedImages)
        assertSame("预算内不复制历史", messages, fitted.messages)
        assertEquals(2, imagesOf(fitted.messages))
    }

    @Test
    fun `the newest image survives and older ones are replaced by a placeholder`() {
        val each = ImageRequestBudget.MAX_REQUEST_IMAGE_BYTES / 2 + 100_000
        val messages = listOf(imageMessage("old-1", each), imageMessage("old-2", each), imageMessage("newest", each))
        val fitted = ImageRequestBudget.fit(messages, ::sizeOf)

        assertEquals("只该发最近那一张", 2, fitted.droppedImages)
        assertEquals("只剩一张图", 1, imagesOf(fitted.messages))
        val texts = textsOf(fitted.messages)
        assertEquals("被省略的两张各留一行占位", 2, texts.count { it == ImageRequestBudget.PLACEHOLDER })
        assertEquals("最近那张所在的消息正文仍在", "newest", messages.last().parts.filterIsInstance<Part.Text>().single().text)
        assertEquals("正文文本仍在", 3, texts.count { it.startsWith("old") || it == "newest" })
    }

    @Test
    fun `a single oversized newest image is still sent`() {
        // 单张就超预算：仍要发出去（它由 jsonRequestBody 的流式路径兜住），不能整条请求没图。
        val huge = ImageRequestBudget.MAX_REQUEST_IMAGE_BYTES * 2
        val fitted = ImageRequestBudget.fit(listOf(imageMessage("only", huge)), ::sizeOf)
        assertEquals(0, fitted.droppedImages)
        assertEquals(1, imagesOf(fitted.messages))
    }

    @Test
    fun `budget accounting keeps every image up to the limit`() {
        val each = ImageRequestBudget.MAX_REQUEST_IMAGE_BYTES / 3
        val messages = (1..3).map { imageMessage("m$it", each) }
        val fitted = ImageRequestBudget.fit(messages, ::sizeOf)
        assertEquals("刚好在预算内应全部保留", 0, fitted.droppedImages)
        assertEquals(3, imagesOf(fitted.messages))

        val oneMore = messages + imageMessage("fourth", each)
        val over = ImageRequestBudget.fit(oneMore, ::sizeOf)
        assertEquals("第四张把预算顶爆：只丢最旧的那一张", 1, over.droppedImages)
        assertEquals(3, imagesOf(over.messages))
    }
}
