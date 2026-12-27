package app.conduit.android.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The shapes a sent message's pictures take, from iOS
 * `UserImageAttachmentPreview.imagePreview` (ChatView.swift:2720-2745) and
 * `PictureGrid` (`Components/PictureGrid.swift:9-116`).
 */
class AttachmentPictureLayoutTest {

    // --- one picture (iOS imagePreview / previewHeight) ---

    @Test
    fun aPictureKeepsItsOwnShapeAt224Wide() {
        assertEquals(224f, AttachmentPictureLayout.WIDTH)
        assertEquals(224f, AttachmentPictureLayout.previewHeight(1000f, 1000f))
        assertEquals(168f, AttachmentPictureLayout.previewHeight(1000f, 750f))
    }

    @Test
    fun aWideOrTallPictureIsHeldBetween120And260() {
        // A panorama would be 112 pt tall: the floor is 120.
        assertEquals(120f, AttachmentPictureLayout.previewHeight(2000f, 1000f))
        // A portrait would be 896 pt tall: the ceiling is 260.
        assertEquals(260f, AttachmentPictureLayout.previewHeight(100f, 400f))
    }

    @Test
    fun anUnknownSizeIsTheDefaultHeight() {
        assertEquals(168f, AttachmentPictureLayout.previewHeight())
        assertEquals(168f, AttachmentPictureLayout.previewHeight(0f, 900f))
        assertEquals(168f, AttachmentPictureLayout.previewHeight(900f, 0f))
    }

    // --- several pictures (iOS PictureGrid) ---

    @Test
    fun twoPicturesSitSideBySide() {
        val plan = PictureGridLayout.plan(2, 300f)

        assertEquals(300f, plan.width)
        assertEquals(180f, plan.height)            // 3/5 of the width
        assertEquals(2, plan.tiles.size)
        assertEquals(PictureGridLayout.Tile(0f, 0f, 149f, 180f), plan.tiles[0])
        assertEquals(PictureGridLayout.Tile(151f, 0f, 149f, 180f), plan.tiles[1])
    }

    @Test
    fun threePicturesAreOneWideOverTwo() {
        val plan = PictureGridLayout.plan(3, 300f)

        assertEquals(300f, plan.width)
        assertEquals(225f, plan.height)            // 3/4 of the width
        // The wide top tile takes 3/5 of the height left under the gap.
        assertEquals(PictureGridLayout.Tile(0f, 0f, 300f, 134f), plan.tiles[0])
        assertEquals(PictureGridLayout.Tile(0f, 136f, 149f, 89f), plan.tiles[1])
        assertEquals(PictureGridLayout.Tile(151f, 136f, 149f, 89f), plan.tiles[2])
    }

    @Test
    fun fourPicturesMakeASquare() {
        val plan = PictureGridLayout.plan(4, 300f)

        assertEquals(300f, plan.width)
        assertEquals(300f, plan.height)
        assertEquals(4, plan.tiles.size)
        assertEquals(PictureGridLayout.Tile(0f, 0f, 149f, 149f), plan.tiles[0])
        assertEquals(PictureGridLayout.Tile(151f, 151f, 149f, 149f), plan.tiles[3])
    }

    @Test
    fun aMosaicIsAtMost300WideAndUsesTheWidthOffered() {
        assertEquals(300f, PictureGridLayout.plan(2, 500f).width)
        assertEquals(286f, PictureGridLayout.plan(2, 286f).width)
        // No width offered (a view asking for its ideal size) plans the full mosaic.
        assertEquals(300f, PictureGridLayout.plan(2, null).width)
        // A bubble narrower than the mosaic: the tiles share what there is.
        val narrow = PictureGridLayout.plan(2, 200f)
        assertEquals(200f, narrow.width)
        assertEquals(99f, narrow.tiles[0].width)
        assertEquals(99f, narrow.tiles[1].width)
    }

    @Test
    fun nineToAMosaicInRowsOfThreeTheShorterRowsFirst() {
        fun rows(count: Int) = PictureGridLayout.plan(count, 300f).tiles.groupBy { it.y }.values.map { it.size }
        assertEquals(
            listOf(listOf(2, 3), listOf(3, 3), listOf(2, 2, 3), listOf(2, 3, 3), listOf(3, 3, 3)),
            (5..9).map(::rows),
        )
        for (count in 5..9) for (width in listOf(300f, 299f, 200f)) {
            val plan = PictureGridLayout.plan(count, width)
            assertEquals(count, plan.tiles.size)
            assertEquals(1, plan.tiles.map { it.height }.distinct().size)
            assertEquals(plan.height, plan.tiles.maxOf { it.y + it.height })
            plan.tiles.groupBy { it.y }.values.forEach { row ->
                assertEquals(width, row.last().x + row.last().width)
                row.zipWithNext { left, right -> assertEquals(PictureGridLayout.SPACING, right.x - left.x - left.width) }
            }
        }
        assertEquals(PictureGridLayout.Tile(200f, 200f, 100f, 98f), PictureGridLayout.plan(9, 300f).tiles.last())
    }

    @Test
    fun onlyNinePicturesGetATileAndTheNinthSaysHowManyMore() {
        assertEquals(9, PictureGridLayout.shownCount(12))
        assertEquals(9, PictureGridLayout.shownCount(9))
        assertEquals(4, PictureGridLayout.shownCount(4))
        assertEquals(2, PictureGridLayout.shownCount(2))
        assertEquals(0, PictureGridLayout.shownCount(0))

        // Twelve pictures: the ninth tile covers itself and the three after
        // it, so it says "+4", counted as on the desktop.
        assertEquals(4, PictureGridLayout.moreCount(12))
        assertEquals(2, PictureGridLayout.moreCount(10))
        assertNull(PictureGridLayout.moreCount(9))
        assertNull(PictureGridLayout.moreCount(1))
    }

    @Test
    fun anEmptyMosaicHasNothingToDraw() {
        val plan = PictureGridLayout.plan(0, 300f)
        assertEquals(0f, plan.width)
        assertEquals(0f, plan.height)
        assertEquals(emptyList<PictureGridLayout.Tile>(), plan.tiles)
    }
}
