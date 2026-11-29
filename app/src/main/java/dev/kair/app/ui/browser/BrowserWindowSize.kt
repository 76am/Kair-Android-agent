package dev.kair.app.ui.browser

/** 小窗宽度占屏幕宽度的比例：0.60 → 0.30（整体缩小一半）→ 0.40（U121 放大，内容约大 1/3）。 */
private const val WINDOW_WIDTH_FRACTION = 0.40f

/** 小窗高度上限占屏幕高度的比例：竖屏下也不至于变成「整屏黑块」。 */
private const val WINDOW_MAX_HEIGHT_FRACTION = 0.62f

/** 尺寸异常（分屏为 0 / 外接屏）时的兜底：9:19.5 竖屏。 */
private const val WINDOW_ASPECT_FALLBACK = 2.1667f

/**
 * 悬浮小窗页面区尺寸：宽度取屏宽 40%（历史：0.60 → 0.30 → 0.40），高度按**当前屏幕的宽高比**
 * 缩放（竖屏 ≈ 9:19.5，横屏 ≈ 19.5:9），形状与真实设备视口一致，而不是平板式的矮胖块。
 *
 * 这是**窗口（外框）**尺寸，不是网页视口：页面本身按原屏尺寸布局，再由
 * [ScaledPageContainer] 等比缩到这么大（U119）。窗口这么小的原因就是「整页缩略」，
 * 不能拿它当网页 CSS 视口。
 *
 * 高度超过屏高 62% 时**缩窄宽度**而不是压扁比例；宽 / 高跌破下限时**按比例一起放大**
 * （下限只兜底，不允许把比例拉变形）。屏幕比例本身异常时退回 9:19.5。
 * 纯函数（无 Android 依赖），边界由 `BrowserWindowSizeTest` 钉住。
 */
internal fun browserWindowSizePx(
    screenWidth: Int,
    screenHeight: Int,
    minWidthPx: Int,
    minHeightPx: Int,
): Pair<Int, Int> {
    val safeWidth = screenWidth.coerceAtLeast(1)
    val ratio = (screenHeight.toFloat() / safeWidth)
        .takeIf { it.isFinite() && it > 0f }
        ?.coerceIn(0.42f, 2.4f)
        ?: WINDOW_ASPECT_FALLBACK
    val maxHeight = (screenHeight * WINDOW_MAX_HEIGHT_FRACTION).toInt()
    var width = (screenWidth * WINDOW_WIDTH_FRACTION).toInt().coerceAtLeast(minWidthPx)
    if (width * ratio > maxHeight) width = (maxHeight / ratio).toInt().coerceAtLeast(minWidthPx)
    var height = (width * ratio).toInt()
    if (height < minHeightPx) {
        // 保比例放大：只抬高度会把横屏小窗压成方块，宁可让宽度跟着涨。
        height = minHeightPx
        width = (height / ratio).toInt()
    }
    return width to height
}
