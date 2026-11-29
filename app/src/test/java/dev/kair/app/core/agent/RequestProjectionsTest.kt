package dev.kair.app.core.agent

import dev.kair.app.core.model.AttachmentRef
import dev.kair.app.core.model.ChatMessage
import dev.kair.app.core.model.Part
import dev.kair.app.core.model.Role
import dev.kair.app.core.storage.AttachmentStore
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.file.Files

/**
 * U124：请求投影必须守住「只追加」的缓存契约。
 *
 * U123 的图片体积预算会在新图进来时把较早的图改写成占位文本 —— 那是改写已有回合，
 * 缓存前缀会从被改写的那条起整段失效（真机反馈：模型一读图，缓存全蹦）。
 * 这里钉住：投影不得删除 / 替换任何历史图片，只允许按引用水合同一字节。
 */
class RequestProjectionsTest {

    @Test
    fun `keeps every historical image instead of dropping older ones`() {
        val store = AttachmentStore(Files.createTempDirectory("kair-projections").toFile())
        val messages = listOf(
            imageMessage("m1", "sha-1"),
            imageMessage("m2", "sha-2"),
            imageMessage("m3", "sha-3"),
        )

        val projected = RequestProjections.project(store, messages)

        assertEquals(
            "投影不得改写历史图片（删图 / 占位会破坏缓存前缀）",
            messages.map { it.parts },
            projected.map { it.parts },
        )
    }

    @Test
    fun `hydrates a referenced image without changing its position`() {
        val dir = Files.createTempDirectory("kair-projections").toFile()
        val store = AttachmentStore(dir)
        val ref = requireNotNull(store.putBytes(byteArrayOf(1, 2, 3), "image/png"))
        val messages = listOf(
            ChatMessage(
                id = "m1",
                role = Role.USER,
                parts = listOf(Part.Text("here"), Part.Image(ref = ref, mediaType = "image/png")),
            ),
        )

        val projected = RequestProjections.project(store, messages)

        val image = projected.single().parts[1] as Part.Image
        assertEquals("水合后图片仍留在原位置", ref, image.ref)
        assertEquals(store.read(ref), image.base64)
    }

    private fun imageMessage(id: String, sha: String) = ChatMessage(
        id = id,
        role = Role.USER,
        parts = listOf(
            Part.Text("image $sha"),
            Part.Image(ref = AttachmentRef(sha256 = sha)),
        ),
    )
}
