package app.conduit.android.ui

import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The shape of one picture a sent message carries, copied from iOS
 * `UserImageAttachmentPreview.imagePreview` (ChatView.swift:2720-2745): 224 pt
 * wide at the picture's own proportions, its height kept between 120 and
 * 260 pt (168 pt while the picture's size isn't known yet).
 *
 * Pure geometry, so the rules are unit tested on the JVM.
 */
object AttachmentPictureLayout {
    /** The preview's width (iOS `frame(width: 224)`). */
    const val WIDTH = 224f

    /** Its height before the picture's own shape is known (iOS `return 168`). */
    const val DEFAULT_HEIGHT = 168f

    const val MIN_HEIGHT = 120f
    const val MAX_HEIGHT = 260f

    /** The picture's corners and its hairline rim on the accent bubble. */
    const val CORNER = 14f
    const val RIM = 1f
    const val RIM_ALPHA = 0.22f

    /** iOS `previewHeight(for:)`: the picture's shape at [WIDTH], held between 120 and 260 pt. */
    fun previewHeight(width: Float, height: Float): Float =
        if (width <= 0f || height <= 0f) DEFAULT_HEIGHT
        else min(MAX_HEIGHT, max(MIN_HEIGHT, WIDTH * height / width))

    /** The height for a picture whose size isn't known yet. */
    fun previewHeight(): Float = DEFAULT_HEIGHT
}

/**
 * Two or more pictures in one message as one fixed mosaic, copied from iOS
 * `PictureGrid` (`Components/PictureGrid.swift:9-116`): two side by side,
 * three as one wide over two and four as a 2 × 2 square. iOS stops there;
 * here five to nine come in rows of three, and past nine the ninth tile says
 * "+N" for itself and the rest. The mosaic is at most 300 pt wide whatever the
 * chat's width.
 *
 * Pure geometry, so the tile frames are unit tested on the JVM.
 */
object PictureGridLayout {
    /** Space between the tiles. */
    const val SPACING = 2f

    /** Tiles shown at most; the last one shown carries the "+N". */
    const val MAX_SHOWN = 9

    /** The widest a mosaic gets, however wide the chat. */
    const val MAX_WIDTH = 300f

    /** The mosaic's outer corners; each tile's own corners are inside it. */
    const val CORNER = 14f
    const val TILE_CORNER = 3f

    /** The "+N" tile's veil (iOS `Color.black.opacity(0.5)`). */
    const val BADGE_ALPHA = 0.5f

    /** One tile's place in the mosaic, in dp from its own top-left. */
    data class Tile(val x: Float, val y: Float, val width: Float, val height: Float)

    /** The mosaic's size and where each shown picture's tile goes. */
    data class Plan(val width: Float, val height: Float, val tiles: List<Tile>)

    /** How many of [count] pictures get a tile of their own. */
    fun shownCount(count: Int): Int = count.coerceIn(0, MAX_SHOWN)

    /** The "+N" on the last tile: the pictures without a tile, and the one under the badge. */
    fun moreCount(total: Int): Int? = if (total > MAX_SHOWN) total - MAX_SHOWN + 1 else null

    /**
     * The mosaic of [count] pictures in [offeredWidth], at most [MAX_WIDTH]
     * wide. A width that isn't known (a view asking for its ideal size) plans
     * the full mosaic.
     */
    fun plan(count: Int, offeredWidth: Float? = null): Plan {
        val shown = shownCount(count)
        if (shown == 0) return Plan(0f, 0f, emptyList())
        val offered = offeredWidth?.takeIf { it.isFinite() }?.let { max(0f, it) } ?: MAX_WIDTH
        val w = max(1f, floor(min(MAX_WIDTH, offered)))
        val half = floor((w - SPACING) / 2f)
        val right = w - half - SPACING
        return when (shown) {
            1 -> {
                val h = (w * 3f / 4f).roundToInt().toFloat()
                Plan(w, h, listOf(Tile(0f, 0f, w, h)))
            }
            2 -> {
                val h = (w * 3f / 5f).roundToInt().toFloat()
                Plan(
                    w, h,
                    listOf(
                        Tile(0f, 0f, half, h),
                        Tile(half + SPACING, 0f, right, h),
                    ),
                )
            }
            3 -> {
                val h = (w * 3f / 4f).roundToInt().toFloat()
                val top = ((h - SPACING) * 3f / 5f).roundToInt().toFloat()
                val bottom = h - SPACING - top
                Plan(
                    w, h,
                    listOf(
                        Tile(0f, 0f, w, top),
                        Tile(0f, top + SPACING, half, bottom),
                        Tile(half + SPACING, top + SPACING, right, bottom),
                    ),
                )
            }
            4 -> {
                val below = half + SPACING
                Plan(
                    w, w,
                    listOf(
                        Tile(0f, 0f, half, half),
                        Tile(half + SPACING, 0f, right, half),
                        Tile(0f, below, half, w - below),
                        Tile(half + SPACING, below, right, w - below),
                    ),
                )
            }
            else -> {
                // The first rows hold two when the count doesn't fill every row with three.
                val rows = (shown + 2) / 3
                val h = floor((w - 2 * SPACING) / 3f)
                val tiles = (0 until rows).flatMap { row ->
                    val columns = if (row < rows * 3 - shown) 2 else 3
                    val each = floor((w - (columns - 1) * SPACING) / columns)
                    List(columns) { column ->
                        val x = column * (each + SPACING)
                        Tile(x, row * (h + SPACING), if (column == columns - 1) w - x else each, h)
                    }
                }
                Plan(w, rows * (h + SPACING) - SPACING, tiles)
            }
        }
    }
}
