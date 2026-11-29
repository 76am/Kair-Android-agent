package dev.kair.app.ui.browser

import android.content.Context
import android.graphics.Canvas
import android.view.MotionEvent
import android.view.View.MeasureSpec
import android.widget.FrameLayout
import kotlin.math.min
import kotlin.math.roundToInt

/** 等比缩放的纯计算结果：子视图缩到多少、在框里怎么摆。 */
internal data class ScaledPageFit(
    val scale: Float,
    val drawnWidth: Int,
    val drawnHeight: Int,
    val offsetX: Float,
    val offsetY: Float,
)

/**
 * 把 `sourceW × sourceH` 的页面等比塞进 `boxW × boxH` 的框里（U119）。
 *
 * 取 `min(宽比, 高比)`：整页**完整可见**优先，绝不裁切；框与源同比例时退化成纯缩放、
 * 没有黑边。框与源不一致（旋转 / 分屏）时留窄边居中。
 */
internal fun scaledPageFit(
    boxWidth: Int,
    boxHeight: Int,
    sourceWidth: Int,
    sourceHeight: Int,
): ScaledPageFit {
    require(boxWidth > 0 && boxHeight > 0) { "box size must be positive: $boxWidth×$boxHeight" }
    require(sourceWidth > 0 && sourceHeight > 0) { "source size must be positive: $sourceWidth×$sourceHeight" }
    val scale = min(boxWidth.toFloat() / sourceWidth, boxHeight.toFloat() / sourceHeight)
    val drawnWidth = (sourceWidth * scale).roundToInt()
    val drawnHeight = (sourceHeight * scale).roundToInt()
    return ScaledPageFit(
        scale = scale,
        drawnWidth = drawnWidth,
        drawnHeight = drawnHeight,
        offsetX = (boxWidth - drawnWidth) / 2f,
        offsetY = (boxHeight - drawnHeight) / 2f,
    )
}

/**
 * 容器自身该报多大（U119 真机回归修复）。
 *
 * 父级给 `EXACTLY`（正常路径：窗口已钉尺寸）时照办；给 `AT_MOST` / `UNSPECIFIED`
 * （ROM 把悬浮窗 LayoutParams 重置成 wrap、按可用上限测量）时退回设计尺寸，
 * 否则内容会被撑到 ~880px、整页缩成居中的窄条。设计尺寸未知（0）时保持旧行为。
 */
internal fun resolveBox(specSize: Int, specMode: Int, preferred: Int): Int = when {
    specMode == MeasureSpec.EXACTLY -> specSize
    preferred <= 0 -> specSize
    specMode == MeasureSpec.AT_MOST -> min(preferred, specSize)
    else -> preferred
}

/**
 * 小窗里的「整页缩略画布」（U119）：子视图按**设备全屏尺寸**测量布局，
 * 再由本容器等比缩到小窗那么大画出来。
 *
 * 解决的问题：窗口只有 0.40 屏宽时，网页会拿到 ~160 CSS px 的视口并按窄条重排
 * （负责人真机反馈：页面被挤变形）。让 WebView 以为自己在全屏，页面布局就与
 * 全屏面板完全一致；窗口本身仍是小窗，整页完整可见。
 *
 * 三点：
 * - [onMeasure] 给子视图 **EXACTLY 原屏尺寸**（CSS 视口 = 设备 dp）；
 * - 自身尺寸在 `EXACTLY` 时取父给的页面区，`AT_MOST` / `UNSPECIFIED` 时退回
 *   [setFrameSize] 给的设计尺寸 —— 悬浮窗一旦被 ROM 重置成 `wrap_content`，
 *   按可用上限测量会把窗口撑到 880px、整页缩成居中的窄条（U119 真机回归）；
 * - [dispatchTouchEvent] 把触摸坐标**反变换**回原屏坐标系再派发，
 *   所以真实手指点击 / 滚动 / 双指缩放都落在正确的页面位置上。
 *
 * `browser_tap` 不受影响：它直接对 WebView 派发事件，用的是 WebView 自身坐标系
 * （CSS 像素 × devicePixelRatio × visualViewport.scale），不经过本容器。
 */
internal class ScaledPageContainer(context: Context) : FrameLayout(context) {

    /** 页面布局尺寸（= 设备屏幕像素）；由窗口宿主给出，随旋转更新。 */
    var sourceWidth: Int = 0
        private set
    var sourceHeight: Int = 0
        private set

    private var fit = ScaledPageFit(scale = 1f, drawnWidth = 0, drawnHeight = 0, offsetX = 0f, offsetY = 0f)

    /** 设计尺寸（小窗页面区，px）：父级给 `AT_MOST` / `UNSPECIFIED` 时用它，不被可用上限撑大。 */
    private var frameWidth: Int = 0
    private var frameHeight: Int = 0

    /** 换页面 / 旋转 / 分屏：更新「原屏尺寸」并重排。 */
    fun setSourceSize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        if (sourceWidth == width && sourceHeight == height) return
        sourceWidth = width
        sourceHeight = height
        requestLayout()
    }

    /** 小窗页面区的设计尺寸（px）；窗口尺寸没被 ROM 重置时与真实可用尺寸一致。 */
    fun setFrameSize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        if (frameWidth == width && frameHeight == height) return
        frameWidth = width
        frameHeight = height
        requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val child = getChildAt(0)
        val boxWidth = resolveBox(
            MeasureSpec.getSize(widthMeasureSpec),
            MeasureSpec.getMode(widthMeasureSpec),
            frameWidth,
        )
        val boxHeight = resolveBox(
            MeasureSpec.getSize(heightMeasureSpec),
            MeasureSpec.getMode(heightMeasureSpec),
            frameHeight,
        )
        if (child == null || sourceWidth <= 0 || sourceHeight <= 0 || boxWidth <= 0 || boxHeight <= 0) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            return
        }
        // 子视图按原屏尺寸布局：这是「页面看到的视口」，与容器大小无关。
        child.measure(
            MeasureSpec.makeMeasureSpec(sourceWidth, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(sourceHeight, MeasureSpec.EXACTLY),
        )
        fit = scaledPageFit(boxWidth, boxHeight, sourceWidth, sourceHeight)
        setMeasuredDimension(boxWidth, boxHeight)
    }

    override fun dispatchDraw(canvas: Canvas) {
        if (fit.scale == 1f && fit.offsetX == 0f && fit.offsetY == 0f) {
            super.dispatchDraw(canvas)
            return
        }
        canvas.save()
        canvas.translate(fit.offsetX, fit.offsetY)
        canvas.scale(fit.scale, fit.scale)
        super.dispatchDraw(canvas)
        canvas.restore()
    }

    /**
     * 进来的坐标是容器的（小窗）坐标系；子视图按原屏坐标命中，逐点除回缩放比例。
     * 每个 pointer 都要变换 —— 双指 pinch 才能保持两指间距与方向。
     */
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (fit.scale == 1f && fit.offsetX == 0f && fit.offsetY == 0f) {
            return super.dispatchTouchEvent(event)
        }
        val mapped = mapToSource(event) ?: return false
        return try {
            super.dispatchTouchEvent(mapped)
        } finally {
            mapped.recycle()
        }
    }

    private fun mapToSource(event: MotionEvent): MotionEvent? {
        val count = event.pointerCount
        if (count == 0) return null
        val props = arrayOfNulls<MotionEvent.PointerProperties>(count)
        val coords = arrayOfNulls<MotionEvent.PointerCoords>(count)
        for (i in 0 until count) {
            val prop = MotionEvent.PointerProperties()
            event.getPointerProperties(i, prop)
            val coord = MotionEvent.PointerCoords()
            event.getPointerCoords(i, coord)
            coord.x = (coord.x - fit.offsetX) / fit.scale
            coord.y = (coord.y - fit.offsetY) / fit.scale
            props[i] = prop
            coords[i] = coord
        }
        return MotionEvent.obtain(
            event.downTime,
            event.eventTime,
            event.action,
            count,
            props,
            coords,
            event.metaState,
            event.buttonState,
            event.xPrecision,
            event.yPrecision,
            event.deviceId,
            event.edgeFlags,
            event.source,
            event.flags,
        )
    }
}
