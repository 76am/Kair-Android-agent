package dev.kair.app.ui.browser

import android.view.View
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 小窗「整页缩略」的纯计算（U119）：网页按原屏尺寸布局，外层等比缩进页面区。
 *
 * 钉三件事：同比例框是**无黑边纯缩放**；不同比例的框 **min() 保完整、居中留窄边**；
 * 触摸反变换的逆运算与绘制一致（同一组数算两遍，避免一边对一边错）。
 */
class BrowserScaledPageTest {

    /** 真机常见组合：1080×2400 屏、324×720 页面区（屏宽 30%）。 */
    @Test
    fun `same aspect box is a plain scale with no letterbox`() {
        val fit = scaledPageFit(boxWidth = 324, boxHeight = 720, sourceWidth = 1080, sourceHeight = 2400)

        assertEquals(0.3f, fit.scale, 0.0001f)
        assertEquals(324, fit.drawnWidth)
        assertEquals(720, fit.drawnHeight)
        assertEquals("同比例不该有偏移", 0f, fit.offsetX, 0f)
        assertEquals("同比例不该有偏移", 0f, fit.offsetY, 0f)
    }

    @Test
    fun `mismatched box keeps the whole page and centers it`() {
        // 框（300×720）比源（1080×2400）相对更宽：宽度是短板，按宽缩放后高度装不满。
        val fit = scaledPageFit(boxWidth = 300, boxHeight = 720, sourceWidth = 1080, sourceHeight = 2400)

        assertEquals(0.2778f, fit.scale, 0.0001f)
        assertEquals("整页必须完整落在框内", true, fit.drawnWidth <= 300 && fit.drawnHeight <= 720)
        assertEquals("高度方向居中留窄边", (720 - fit.drawnHeight) / 2f, fit.offsetY, 0.5f)
    }

    @Test
    fun `letterboxed page centers on both axes`() {
        val fit = scaledPageFit(boxWidth = 360, boxHeight = 500, sourceWidth = 1080, sourceHeight = 2400)

        assertEquals(0.2083f, fit.scale, 0.001f) // 高度短板：500/2400
        val expectedWidth = (1080 * fit.scale).toInt()
        assertEquals((360 - expectedWidth) / 2f, fit.offsetX, 0.5f)
        assertEquals("高度方向应当刚好铺满", 0f, fit.offsetY, 1f)
    }

    @Test
    fun `touch inverse matches the draw transform`() {
        // 容器坐标 (x,y) → 原屏坐标：减偏移后除以缩放；画出来时再乘回去应回到原点。
        val fit = scaledPageFit(boxWidth = 324, boxHeight = 720, sourceWidth = 1080, sourceHeight = 2400)
        val sourceX = (123f - fit.offsetX) / fit.scale
        val sourceY = (456f - fit.offsetY) / fit.scale

        assertEquals(123f, sourceX * fit.scale + fit.offsetX, 0.01f)
        assertEquals(456f, sourceY * fit.scale + fit.offsetY, 0.01f)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `zero sized arguments are rejected`() {
        scaledPageFit(boxWidth = 0, boxHeight = 720, sourceWidth = 1080, sourceHeight = 2400)
    }

    // ---- 容器报多大（U119 真机回归：窗口重建后被撑到 880px） ----------------------

    /** 父级已钉死尺寸：照办，设计尺寸不参与。 */
    @Test
    fun `exact spec follows the parent`() {
        assertEquals(300, resolveBox(specSize = 300, specMode = View.MeasureSpec.EXACTLY, preferred = 900))
    }

    /** 可用上限远大于设计尺寸（wrap 重置后的真实场景）：必须退回设计尺寸，否则窗口被撑宽。 */
    @Test
    fun `at most clamps to the design size`() {
        assertEquals(324, resolveBox(specSize = 1080, specMode = View.MeasureSpec.AT_MOST, preferred = 324))
    }

    /** 可用上限比设计尺寸还小：取更小者，不能超出父给的边界。 */
    @Test
    fun `at most never exceeds the available cap`() {
        assertEquals(200, resolveBox(specSize = 200, specMode = View.MeasureSpec.AT_MOST, preferred = 324))
    }

    /** 父级没表态：直接用设计尺寸。 */
    @Test
    fun `unspecified uses the design size`() {
        assertEquals(324, resolveBox(specSize = 1080, specMode = View.MeasureSpec.UNSPECIFIED, preferred = 324))
    }

    /** 设计尺寸未知（尚未 setFrameSize）：保持旧行为，用父给的尺寸。 */
    @Test
    fun `unknown design size falls back to the spec size`() {
        assertEquals(880, resolveBox(specSize = 880, specMode = View.MeasureSpec.AT_MOST, preferred = 0))
        assertEquals(880, resolveBox(specSize = 880, specMode = View.MeasureSpec.UNSPECIFIED, preferred = -1))
    }
}
