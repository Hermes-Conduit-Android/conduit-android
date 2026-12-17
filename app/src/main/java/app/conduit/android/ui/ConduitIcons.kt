package app.conduit.android.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * Hand-built icons matching iOS's SF Symbols, which are thin outlines at
 * regular weight. Every use inside an `IconButton` must also carry a
 * `contentDescription`.
 *
 * SF Symbol → this object (iOS source in brackets):
 * - magnifyingglass → [Search] (V2ChatsView.swift:2627)
 * - folder → [Folder] (V2ChatsView.swift:908)
 * - square.grid.2x2 → [Grid] (V2ChatsView.swift:922)
 * - line.3.horizontal.decrease → [Filter] (V2ChatsView.swift:1135)
 * - square.and.pencil → [Compose] (V2ChatsView.swift:953)
 * - bubble.left.and.bubble.right → [Tabs] (V2Shell.swift:2501)
 * - bubble.left.fill → [Chat] (V2SessionRow.swift:119, a row's source)
 * - checklist → [Checklist] (V2Shell tab)
 * - person.2 → [People] (V2Shell tab)
 * - slider.horizontal.3 → [Sliders] (V2Shell tab)
 * - chevron.backward / chevron.right → [ChevronBack], [ChevronRight]
 * - chevron.down (turned right when collapsed) → [ChevronDown]
 * - face.smiling → [Smile] (MessageReactionViews.swift:162, the React button)
 * - doc.on.doc → [Copy] (ChatView.swift:3138, the Copy button)
 * - quote.bubble → [QuoteBubble] (ChatView.swift:3197)
 * - text.quote → [TextQuote] (ChatView.swift:2024)
 * - arrow.triangle.branch → [Branch] (ChatView.swift:3205)
 * - speaker.wave.2 → [SpeakerWave] (ChatView.swift:3337, Read Aloud)
 * - arrow.clockwise → [Refresh] (ChatView.swift:3219, Retry)
 * - pin.fill → [Pin] (ChatView.swift:3233)
 * - pencil → [Pencil] (ChatView.swift:2040, Edit and resend)
 * - ellipsis → [Ellipsis] (ChatView.swift:3245, the row's More menu)
 * - play.circle.fill → [PlayCircleFill] (RichMediaCardViews.swift:114-119, 431-437)
 * - checkmark → [Checkmark] (RichReviewCardViews.swift:451, a picked option)
 * - forward.circle → [ForwardCircle] (RichReviewCardViews.swift:363, 399, a skip)
 * - pencil.circle.fill → [PencilCircleFill] (RichReviewCardViews.swift:398, a change)
 * - hand.tap → [HandTap] (RichReviewCardViews.swift:329, a quick pick's head)
 * - rectangle.split.2x1 → [RectangleSplit] (RichReviewCardViews.swift:329, a review's head)
 * - arrow.up.left.and.arrow.down.right → [Expand] (RichReviewCardViews.swift:437, 796)
 * - iphone / ipad / desktopcomputer → [Iphone], [Ipad], [Desktop] (RichReviewCardViews.swift:496-502)
 */
object ConduitIcons {

    /** `chevron.backward`, 17 pt semibold in the chat toolbar. */
    val ChevronBack: ImageVector = outline("ChevronBack", 2.2f) {
        moveTo(15f, 4.5f); lineTo(7.5f, 12f); lineTo(15f, 19.5f)
    }

    val ChevronRight: ImageVector = outline("ChevronRight", 2.2f) {
        moveTo(9f, 4.5f); lineTo(16.5f, 12f); lineTo(9f, 19.5f)
    }

    val ChevronDown: ImageVector = outline("ChevronDown", 2.2f) {
        moveTo(4.5f, 9f); lineTo(12f, 16.5f); lineTo(19.5f, 9f)
    }

    /** `xmark`. */
    val Xmark: ImageVector = outline("Xmark", 2f) {
        moveTo(6f, 6f); lineTo(18f, 18f)
        moveTo(18f, 6f); lineTo(6f, 18f)
    }

    /** The error chevron iOS rotates 90° when a section opens. */
    val Disclosure: ImageVector = ChevronRight

    val Add: ImageVector = build("Add") {
        moveTo(19f, 13f); horizontalLineTo(13f); verticalLineTo(19f)
        horizontalLineTo(11f); verticalLineTo(13f); horizontalLineTo(5f)
        verticalLineTo(11f); horizontalLineTo(11f); verticalLineTo(5f)
        horizontalLineTo(13f); verticalLineTo(11f); horizontalLineTo(19f); close()
    }

    val Send: ImageVector = build("Send") {
        moveTo(2.01f, 21f); lineTo(23f, 12f); lineTo(2.01f, 3f); lineTo(2f, 10f)
        lineTo(15f, 12f); lineTo(2f, 14f); close()
    }

    /** `paperplane.fill`: Send text, a card's note on its way. */
    val Paperplane: ImageVector = build("Paperplane") {
        moveTo(2.6f, 11.1f); lineTo(21.6f, 3.2f); lineTo(14.3f, 21.2f); lineTo(11.1f, 13.7f); close()
    }

    val ArrowUp: ImageVector = build("ArrowUp") {
        moveTo(12f, 4f); lineTo(19f, 11f); lineTo(17.6f, 12.4f)
        lineTo(13f, 7.8f); verticalLineTo(20f); horizontalLineTo(11f)
        verticalLineTo(7.8f); lineTo(6.4f, 12.4f); lineTo(5f, 11f); close()
    }

    val Stop: ImageVector = build("Stop") {
        moveTo(6f, 6f); horizontalLineTo(18f); verticalLineTo(18f); horizontalLineTo(6f); close()
    }

    /** `pause.fill`: the Read Aloud player's pause (`ReadAloudPlayerBar.swift`). */
    val Pause: ImageVector = build("Pause") {
        moveTo(7f, 6f); horizontalLineTo(10.5f); verticalLineTo(18f); horizontalLineTo(7f); close()
        moveTo(13.5f, 6f); horizontalLineTo(17f); verticalLineTo(18f); horizontalLineTo(13.5f); close()
    }

    val MoreVert: ImageVector = build("MoreVert") {
        dot(12f, 5f); dot(12f, 12f); dot(12f, 19f)
    }

    /** `magnifyingglass`: a 6.5 pt ring and its handle. */
    val Search: ImageVector = outline("Search", 2.1f) {
        moveTo(17f, 10.5f)
        arcTo(6.5f, 6.5f, 0f, true, true, 4f, 10.5f)
        arcTo(6.5f, 6.5f, 0f, true, true, 17f, 10.5f)
        close()
        moveTo(15.3f, 15.3f); lineTo(20.5f, 20.5f)
    }

    /** `folder`: the tab along the top edge. */
    val Folder: ImageVector = outline("Folder", 2f) {
        moveTo(3.2f, 7.6f)
        arcTo(2.6f, 2.6f, 0f, false, true, 5.8f, 5f)
        horizontalLineTo(9.2f)
        lineTo(11.4f, 7.6f)
        horizontalLineTo(18.2f)
        arcTo(2.6f, 2.6f, 0f, false, true, 20.8f, 10.2f)
        verticalLineTo(17.4f)
        arcTo(2.6f, 2.6f, 0f, false, true, 18.2f, 20f)
        horizontalLineTo(5.8f)
        arcTo(2.6f, 2.6f, 0f, false, true, 3.2f, 17.4f)
        close()
    }

    /** `house`: Home's project tile (V2ChatsView.swift:3882). */
    val House: ImageVector = outline("House", 1.9f) {
        moveTo(3.5f, 10.5f); lineTo(12f, 3.5f); lineTo(20.5f, 10.5f)
        moveTo(5.5f, 9.2f); verticalLineTo(19f)
        arcTo(1.4f, 1.4f, 0f, false, false, 6.9f, 20.4f)
        horizontalLineTo(17.1f)
        arcTo(1.4f, 1.4f, 0f, false, false, 18.5f, 19f)
        verticalLineTo(9.2f)
        moveTo(10f, 20.4f); verticalLineTo(14.5f)
        horizontalLineTo(14f); verticalLineTo(20.4f)
    }

    /** `square.grid.2x2`: four rounded squares. */
    val Grid: ImageVector = outline("Grid", 2f) {
        roundSquare(4f, 4f, 7f, 2.2f)
        roundSquare(13f, 4f, 7f, 2.2f)
        roundSquare(4f, 13f, 7f, 2.2f)
        roundSquare(13f, 13f, 7f, 2.2f)
    }

    /** `line.3.horizontal.decrease`: three lines, longest on top. */
    val Filter: ImageVector = outline("Filter", 2f) {
        moveTo(4f, 6.5f); horizontalLineTo(20f)
        moveTo(6.5f, 12f); horizontalLineTo(17.5f)
        moveTo(9.5f, 17.5f); horizontalLineTo(14.5f)
    }

    /** `square.and.pencil`: the squared page and the pencil across its corner. */
    val Compose: ImageVector = outline("Compose", 1.9f) {
        moveTo(16f, 4.4f)
        horizontalLineTo(6.4f)
        arcTo(2.4f, 2.4f, 0f, false, false, 4f, 6.8f)
        verticalLineTo(17.6f)
        arcTo(2.4f, 2.4f, 0f, false, false, 6.4f, 20f)
        horizontalLineTo(17.2f)
        arcTo(2.4f, 2.4f, 0f, false, false, 19.6f, 17.6f)
        verticalLineTo(11f)
        moveTo(13.4f, 16.2f)
        lineTo(20.2f, 9.4f)
        lineTo(22f, 11.2f)
        lineTo(15.2f, 18f)
        close()
    }

    /** `bubble.left.fill`: the row's source icon, a filled bubble with its tail. */
    val Chat: ImageVector = build("Chat") {
        moveTo(21.2f, 6.2f)
        arcTo(2.4f, 2.4f, 0f, false, false, 18.8f, 3.8f)
        horizontalLineTo(5.2f)
        arcTo(2.4f, 2.4f, 0f, false, false, 2.8f, 6.2f)
        verticalLineTo(14.4f)
        arcTo(2.4f, 2.4f, 0f, false, false, 5.2f, 16.8f)
        horizontalLineTo(7.6f)
        verticalLineTo(20.4f)
        lineTo(11.8f, 16.8f)
        horizontalLineTo(18.8f)
        arcTo(2.4f, 2.4f, 0f, false, false, 21.2f, 14.4f)
        close()
    }

    /** `bubble.left.and.bubble.right`: the Chats tab's two outlined bubbles. */
    val Tabs: ImageVector = outline("Tabs", 1.9f) {
        // The right bubble, behind.
        moveTo(12.2f, 4.4f)
        horizontalLineTo(18.9f)
        arcTo(2.5f, 2.5f, 0f, false, true, 21.4f, 6.9f)
        verticalLineTo(12.4f)
        arcTo(2.5f, 2.5f, 0f, false, true, 18.9f, 14.9f)
        horizontalLineTo(18f)
        verticalLineTo(17.8f)
        lineTo(15.1f, 14.9f)
        // The left bubble, in front and a little lower.
        moveTo(11.8f, 7.4f)
        horizontalLineTo(5.6f)
        arcTo(2.5f, 2.5f, 0f, false, false, 3.1f, 9.9f)
        verticalLineTo(15.4f)
        arcTo(2.5f, 2.5f, 0f, false, false, 5.6f, 17.9f)
        horizontalLineTo(6.2f)
        verticalLineTo(21f)
        lineTo(9.3f, 17.9f)
        horizontalLineTo(11.8f)
        arcTo(2.5f, 2.5f, 0f, false, false, 14.3f, 15.4f)
        verticalLineTo(9.9f)
        arcTo(2.5f, 2.5f, 0f, false, false, 11.8f, 7.4f)
        close()
    }

    /** `checklist`: three ticked rows. */
    val Checklist: ImageVector = outline("Checklist", 1.9f) {
        tickRow(3.6f, 6.2f)
        tickRow(3.6f, 12f)
        tickRow(3.6f, 17.8f)
    }

    /** `person.2`: two outlined people. */
    val People: ImageVector = outline("People", 1.9f) {
        // Front person.
        moveTo(10.6f, 5.2f)
        arcTo(3.4f, 3.4f, 0f, true, true, 3.8f, 5.2f)
        arcTo(3.4f, 3.4f, 0f, true, true, 10.6f, 5.2f)
        close()
        moveTo(2.6f, 19.4f)
        verticalLineTo(17.4f)
        arcTo(4.6f, 4.6f, 0f, false, true, 7.2f, 12.8f)
        horizontalLineTo(7.4f)
        arcTo(4.6f, 4.6f, 0f, false, true, 12f, 17.4f)
        verticalLineTo(19.4f)
        // The person behind.
        moveTo(16f, 5.8f)
        arcTo(3f, 3f, 0f, false, true, 16f, 11.8f)
        moveTo(16.4f, 13.4f)
        arcTo(4.4f, 4.4f, 0f, false, true, 21.4f, 17.8f)
        verticalLineTo(19.4f)
    }

    /** `slider.horizontal.3`: three lines with their knobs. */
    val Sliders: ImageVector = outline("Sliders", 1.9f) {
        moveTo(3.4f, 6.6f); horizontalLineTo(20.6f)
        moveTo(10.2f, 4.2f); verticalLineTo(9f)
        moveTo(3.4f, 12f); horizontalLineTo(20.6f)
        moveTo(15.6f, 9.6f); verticalLineTo(14.4f)
        moveTo(3.4f, 17.4f); horizontalLineTo(20.6f)
        moveTo(7.4f, 15f); verticalLineTo(19.8f)
    }

    /** `doc.on.doc`: the page in front and the one peeking out behind it. */
    val Copy: ImageVector = outline("Copy", 1.9f) {
        roundSquare(7.6f, 7.6f, 14f, 2.4f)
        // The back page, only the edge the front one leaves showing.
        moveTo(7.4f, 16.6f)
        horizontalLineTo(5.6f)
        arcTo(2.4f, 2.4f, 0f, false, true, 3.2f, 14.2f)
        verticalLineTo(5.6f)
        arcTo(2.4f, 2.4f, 0f, false, true, 5.6f, 3.2f)
        horizontalLineTo(14.2f)
        arcTo(2.4f, 2.4f, 0f, false, true, 16.6f, 5.6f)
        verticalLineTo(7.5f)
    }

    val Refresh: ImageVector = outline("Refresh", 2f) {
        moveTo(20f, 12f)
        arcTo(8f, 8f, 0f, true, true, 17.2f, 6f)
        moveTo(17.4f, 3.2f); verticalLineTo(6.6f); horizontalLineTo(21f)
    }

    /** `checkmark.circle.fill`: a filled disc with the tick cut out. */
    val CheckCircle: ImageVector = ImageVector.Builder(
        name = "CheckCircle",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        path(
            fill = SolidColor(Color.Black),
            pathFillType = androidx.compose.ui.graphics.PathFillType.EvenOdd,
        ) {
            circle(12f, 12f, 8f)
            moveTo(7.1f, 12.4f)
            lineTo(10.2f, 15.5f)
            lineTo(17.2f, 8.5f)
            lineTo(15.8f, 7.1f)
            lineTo(10.2f, 12.7f)
            lineTo(8.5f, 11f)
            close()
        }
    }.build()

    val Settings: ImageVector = Sliders

    /** `gearshape`, for the Settings rows. */
    val Gear: ImageVector = outline("Gear", 1.9f) {
        circle(12f, 12f, 3.2f)
        moveTo(12f, 2.8f); lineTo(12f, 5.2f)
        moveTo(12f, 18.8f); lineTo(12f, 21.2f)
        moveTo(2.8f, 12f); lineTo(5.2f, 12f)
        moveTo(18.8f, 12f); lineTo(21.2f, 12f)
        moveTo(5.5f, 5.5f); lineTo(7.2f, 7.2f)
        moveTo(16.8f, 16.8f); lineTo(18.5f, 18.5f)
        moveTo(18.5f, 5.5f); lineTo(16.8f, 7.2f)
        moveTo(7.2f, 16.8f); lineTo(5.5f, 18.5f)
    }

    /** `face.smiling`: the row's React button, a face with two eyes and a smile. */
    val Smile: ImageVector = outlineWithFill(
        name = "Smile",
        width = 1.9f,
        stroke = {
            circle(12f, 12f, 9.4f)
            moveTo(8.7f, 14.3f)
            arcTo(3.5f, 3.5f, 0f, false, false, 15.3f, 14.3f)
        },
        fill = {
            eye(9.1f, 9.8f)
            eye(14.9f, 9.8f)
        },
    )

    /** `quote.bubble`: the bubble, its two marks and the tail off its foot. */
    val QuoteBubble: ImageVector = outlineWithFill(
        name = "QuoteBubble",
        width = 1.8f,
        stroke = {
            moveTo(8.6f, 3.6f)
            horizontalLineTo(15.8f)
            arcTo(4.8f, 4.8f, 0f, false, true, 20.6f, 8.4f)
            verticalLineTo(12.4f)
            arcTo(4.8f, 4.8f, 0f, false, true, 15.8f, 17.2f)
            horizontalLineTo(8.6f)
            arcTo(4.8f, 4.8f, 0f, false, true, 3.8f, 12.4f)
            verticalLineTo(8.4f)
            arcTo(4.8f, 4.8f, 0f, false, true, 8.6f, 3.6f)
            close()
            // Its two marks, side by side in the middle.
            quoteMark(7.3f, 7.6f, 5.2f, 2.4f)
            quoteMark(13.9f, 7.6f, 5.2f, 2.4f)
        },
        fill = {
            moveTo(9.6f, 16.4f)
            lineTo(5.6f, 20.6f)
            lineTo(5.6f, 16.4f)
            close()
        },
    )

    /** `text.quote`: the two marks a sent message's Quote stands on. */
    val TextQuote: ImageVector = outline("TextQuote", 1.9f) {
        quoteMark(7.2f, 5f, 14f, 2.8f)
        quoteMark(16.8f, 5f, 14f, 2.8f)
    }

    /** `arrow.triangle.branch`: one stem parting into two headed branches. */
    val Branch: ImageVector = outlineWithFill(
        name = "Branch",
        width = 1.9f,
        stroke = {
            moveTo(12f, 20.8f)
            verticalLineTo(14.6f)
            moveTo(12f, 14.6f)
            lineTo(7f, 9.6f)
            moveTo(12f, 14.6f)
            lineTo(17f, 9.6f)
        },
        fill = {
            // The heads, one on each branch's end.
            moveTo(5.1f, 7.7f); lineTo(8.4f, 8.2f); lineTo(5.6f, 11f); close()
            moveTo(18.9f, 7.7f); lineTo(15.6f, 8.2f); lineTo(18.4f, 11f); close()
        },
    )

    /** `speaker.wave.2`: Read Aloud's speaker and its two waves. */
    val SpeakerWave: ImageVector = outline("SpeakerWave", 1.9f) {
        moveTo(2.2f, 9.6f)
        horizontalLineTo(4.8f)
        lineTo(10.6f, 5f)
        verticalLineTo(19f)
        lineTo(4.8f, 14.4f)
        horizontalLineTo(2.2f)
        close()
        moveTo(13.6f, 8.6f)
        arcTo(5.4f, 5.4f, 0f, false, true, 13.6f, 15.4f)
        moveTo(16.6f, 6.6f)
        arcTo(8.2f, 8.2f, 0f, false, true, 16.6f, 17.4f)
    }

    /** `pin.fill`: the Pin reply thumbtack. */
    val Pin: ImageVector = outlineWithFill(
        name = "Pin",
        width = 1.9f,
        stroke = {
            moveTo(12f, 12.6f)
            verticalLineTo(20.6f)
        },
        fill = {
            // The body, swelling into its collar.
            moveTo(6.4f, 11.2f); lineTo(7.8f, 3.2f); horizontalLineTo(16.2f)
            lineTo(17.6f, 11.2f); close()
            moveTo(5.2f, 11.2f); horizontalLineTo(18.8f); verticalLineTo(12.8f)
            horizontalLineTo(5.2f); close()
        },
    )

    /** `pencil`: the pencil of Edit and resend, with its ferrule. */
    val Pencil: ImageVector = outlineWithFill(
        name = "Pencil",
        width = 1.9f,
        stroke = {
            // The band between the body and the cap.
            moveTo(14.5f, 7.1f)
            lineTo(16.9f, 9.5f)
        },
        fill = {
            moveTo(3.2f, 20.8f)
            lineTo(3.6f, 17.4f)
            lineTo(16.3f, 4.7f)
            lineTo(19.3f, 7.7f)
            lineTo(6.6f, 20.4f)
            close()
        },
    )

    /** `ellipsis`: the row's ⋯ menu. */
    val Ellipsis: ImageVector = build("Ellipsis") {
        dot(4.9f, 12f, 1.9f)
        dot(12f, 12f, 1.9f)
        dot(19.1f, 12f, 1.9f)
    }

    // ---- Rich cards (Plan 2 Task 2.6, iOS Conduit/Cards) ----

    /** `mappin`: a pin's head and its foot, for a place. */
    val Mappin: ImageVector = outline("Mappin", 1.9f) {
        moveTo(12f, 21f)
        curveTo(9.1f, 17.1f, 5.5f, 13.5f, 5.5f, 9.9f)
        arcTo(6.5f, 6.5f, 0f, true, true, 18.5f, 9.9f)
        curveTo(18.5f, 13.5f, 14.9f, 17.1f, 12f, 21f)
        close()
        circle(12f, 9.8f, 2.2f)
    }

    /** `map`: a folded map with its two folds. */
    val Map: ImageVector = outline("Map", 1.9f) {
        moveTo(3.2f, 6.4f)
        lineTo(9f, 4f)
        lineTo(15f, 6.4f)
        lineTo(20.8f, 4f)
        verticalLineTo(17.6f)
        lineTo(15f, 20f)
        lineTo(9f, 17.6f)
        lineTo(3.2f, 20f)
        close()
        moveTo(9f, 4f); verticalLineTo(17.6f)
        moveTo(15f, 6.4f); verticalLineTo(20f)
    }

    /** `banknote`: a note and its printed circle. */
    val Banknote: ImageVector = outline("Banknote", 1.9f) {
        roundRect(2.4f, 6.2f, 19.2f, 11.6f, 2.2f)
        circle(12f, 12f, 2.6f)
    }

    /** `clock`: the face and its hands. */
    val Clock: ImageVector = outline("Clock", 2f) {
        circle(12f, 12f, 8.6f)
        moveTo(12f, 6.8f); verticalLineTo(12.2f); lineTo(16.2f, 14.6f)
    }

    /** `star`: the rating's empty star. */
    val Star: ImageVector = outline("Star", 1.7f) {
        star(12f, 12.4f, 8.4f, 3.8f)
    }

    /** `star.fill`: the rating's filled star. */
    val StarFill: ImageVector = build("StarFill") {
        star(12f, 12.4f, 8.4f, 3.8f)
    }

    /** `phone.fill`: a handset held across the diagonal. */
    val Phone: ImageVector = build("Phone") {
        moveTo(4.2f, 8.4f)
        curveTo(4.2f, 5.8f, 5.8f, 4.2f, 8.4f, 4.2f)
        horizontalLineTo(9.6f)
        curveTo(10.3f, 4.2f, 10.9f, 4.8f, 10.9f, 5.5f)
        verticalLineTo(8.2f)
        curveTo(10.9f, 8.9f, 10.3f, 9.5f, 9.6f, 9.5f)
        horizontalLineTo(8.6f)
        curveTo(8.1f, 9.5f, 7.7f, 9.9f, 7.7f, 10.4f)
        curveTo(7.7f, 13.2f, 10.8f, 16.3f, 13.6f, 16.3f)
        curveTo(14.1f, 16.3f, 14.5f, 15.9f, 14.5f, 15.4f)
        verticalLineTo(14.4f)
        curveTo(14.5f, 13.7f, 15.1f, 13.1f, 15.8f, 13.1f)
        horizontalLineTo(18.5f)
        curveTo(19.2f, 13.1f, 19.8f, 13.7f, 19.8f, 14.4f)
        verticalLineTo(15.6f)
        curveTo(19.8f, 18.2f, 18.2f, 19.8f, 15.6f, 19.8f)
        curveTo(9.3f, 19.8f, 4.2f, 14.7f, 4.2f, 8.4f)
        close()
    }

    /** `envelope`: the envelope and its flap. */
    val Envelope: ImageVector = outline("Envelope", 1.9f) {
        roundRect(2.6f, 5.2f, 18.8f, 13.6f, 2.2f)
        moveTo(3.8f, 6.6f); lineTo(12f, 12.4f); lineTo(20.2f, 6.6f)
    }

    /** `safari.fill`: a compass ring and its needle. */
    val Globe: ImageVector = outlineWithFill(
        name = "Globe",
        width = 1.9f,
        stroke = { circle(12f, 12f, 8.6f) },
        fill = {
            moveTo(16.2f, 7.8f)
            lineTo(13.4f, 13.4f)
            lineTo(7.8f, 16.2f)
            lineTo(10.6f, 10.6f)
            close()
        },
    )

    /** `person.crop.circle.badge.plus`: a person and the plus beside them. */
    val PersonAdd: ImageVector = outline("PersonAdd", 1.9f) {
        moveTo(10.5f, 4.6f)
        arcTo(3.5f, 3.5f, 0f, true, true, 3.5f, 4.6f)
        arcTo(3.5f, 3.5f, 0f, true, true, 10.5f, 4.6f)
        close()
        moveTo(2.6f, 20f)
        verticalLineTo(18.2f)
        arcTo(4.6f, 4.6f, 0f, false, true, 7.2f, 13.6f)
        horizontalLineTo(7.4f)
        arcTo(4.6f, 4.6f, 0f, false, true, 12f, 18.2f)
        verticalLineTo(20f)
        moveTo(18.4f, 13f); verticalLineTo(19.6f)
        moveTo(15.1f, 16.3f); horizontalLineTo(21.7f)
    }

    /** `link`: two interlocked links. */
    val Link: ImageVector = outline("Link", 1.8f) {
        roundRect(2.2f, 8.8f, 10f, 6.4f, 3.2f)
        roundRect(11.8f, 8.8f, 10f, 6.4f, 3.2f)
        moveTo(9.4f, 12f); horizontalLineTo(14.6f)
    }

    /** `doc.text`: a page with a folded corner and its lines. */
    val DocText: ImageVector = outline("DocText", 1.8f) {
        moveTo(6.2f, 3.2f)
        horizontalLineTo(13.4f)
        lineTo(18.2f, 8f)
        verticalLineTo(18.8f)
        arcTo(2.2f, 2.2f, 0f, false, true, 16f, 21f)
        horizontalLineTo(6.2f)
        arcTo(2.2f, 2.2f, 0f, false, true, 4f, 18.8f)
        verticalLineTo(5.4f)
        arcTo(2.2f, 2.2f, 0f, false, true, 6.2f, 3.2f)
        close()
        moveTo(13.2f, 3.4f); verticalLineTo(8f); horizontalLineTo(18f)
        moveTo(7.2f, 12.2f); horizontalLineTo(15f)
        moveTo(7.2f, 15.8f); horizontalLineTo(15f)
    }

    /** `text.bubble`: a bubble with two lines, for Hermes' own words. */
    val TextBubble: ImageVector = outline("TextBubble", 1.8f) {
        moveTo(8.4f, 4f)
        horizontalLineTo(15.6f)
        arcTo(4.6f, 4.6f, 0f, false, true, 20.2f, 8.6f)
        verticalLineTo(13.4f)
        arcTo(4.6f, 4.6f, 0f, false, true, 15.6f, 18f)
        horizontalLineTo(8.4f)
        arcTo(4.6f, 4.6f, 0f, false, true, 3.8f, 13.4f)
        verticalLineTo(8.6f)
        arcTo(4.6f, 4.6f, 0f, false, true, 8.4f, 4f)
        close()
        moveTo(7.4f, 9.2f); horizontalLineTo(16.6f)
        moveTo(7.4f, 12.8f); horizontalLineTo(13.4f)
    }

    /** `lightbulb`: a callout's tip. */
    val Lightbulb: ImageVector = outline("Lightbulb", 1.9f) {
        moveTo(8.9f, 14.2f)
        curveTo(7.6f, 13.2f, 6.8f, 11.6f, 6.8f, 9.8f)
        arcTo(5.2f, 5.2f, 0f, true, true, 17.2f, 9.8f)
        curveTo(17.2f, 11.6f, 16.4f, 13.2f, 15.1f, 14.2f)
        curveTo(14.6f, 14.6f, 14.3f, 15.2f, 14.3f, 15.8f)
        verticalLineTo(16.4f)
        horizontalLineTo(9.7f)
        verticalLineTo(15.8f)
        curveTo(9.7f, 15.2f, 9.4f, 14.6f, 8.9f, 14.2f)
        close()
        moveTo(9.9f, 18.6f); horizontalLineTo(14.1f)
        moveTo(10.6f, 20.8f); horizontalLineTo(13.4f)
    }

    /** `info.circle`: a callout's note. */
    val InfoCircle: ImageVector = outlineWithFill(
        name = "InfoCircle",
        width = 2f,
        stroke = {
            circle(12f, 12f, 8.6f)
            moveTo(12f, 10.8f); verticalLineTo(16.6f)
        },
        fill = { dot(12f, 7.9f, 1f) },
    )

    /** `exclamationmark.triangle`: a callout's warning. */
    val WarningTriangle: ImageVector = outlineWithFill(
        name = "WarningTriangle",
        width = 1.9f,
        stroke = {
            moveTo(12f, 3.6f)
            lineTo(21.4f, 19.8f)
            horizontalLineTo(2.6f)
            close()
            moveTo(12f, 9.2f); verticalLineTo(14.2f)
        },
        fill = { dot(12f, 17f, 1.05f) },
    )

    /** `arrow.down.circle`: where a live card was brought up to date. */
    val ArrowDownCircle: ImageVector = outline("ArrowDownCircle", 1.9f) {
        circle(12f, 12f, 8.6f)
        moveTo(12f, 6.8f); verticalLineTo(15.4f)
        moveTo(8.8f, 12.4f); lineTo(12f, 15.6f); lineTo(15.2f, 12.4f)
    }

    /** `circle`: a milestone not yet done. */
    val CircleOutline: ImageVector = outline("CircleOutline", 1.8f) {
        circle(12f, 12f, 8.4f)
    }

    /** `arrow.up.right`: a stat that rose. */
    val ArrowUpRight: ImageVector = outline("ArrowUpRight", 2f) {
        moveTo(7f, 17f); lineTo(17f, 7f)
        moveTo(8.5f, 7f); horizontalLineTo(17f); verticalLineTo(15.5f)
    }

    /** `arrow.down.right`: a stat that fell. */
    val ArrowDownRight: ImageVector = outline("ArrowDownRight", 2f) {
        moveTo(7f, 7f); lineTo(17f, 17f)
        moveTo(17f, 8.5f); verticalLineTo(17f); horizontalLineTo(8.5f)
    }

    /** `arrow.right`: a stat that held. */
    val ArrowRight: ImageVector = outline("ArrowRight", 2f) {
        moveTo(4f, 12f); horizontalLineTo(20f)
        moveTo(13.5f, 5.5f); lineTo(20f, 12f); lineTo(13.5f, 18.5f)
    }

    /** `plus.circle`: an option's good point. */
    val PlusCircle: ImageVector = outline("PlusCircle", 1.8f) {
        circle(12f, 12f, 8.4f)
        moveTo(12f, 7.8f); verticalLineTo(16.2f)
        moveTo(7.8f, 12f); horizontalLineTo(16.2f)
    }

    /** `minus.circle`: an option's drawback. */
    val MinusCircle: ImageVector = outline("MinusCircle", 1.8f) {
        circle(12f, 12f, 8.4f)
        moveTo(7.8f, 12f); horizontalLineTo(16.2f)
    }

    /** `timer`: a step's countdown, ready to start. */
    val Timer: ImageVector = outline("Timer", 1.9f) {
        circle(12f, 13.4f, 7.2f)
        moveTo(12f, 3.2f); verticalLineTo(6.2f)
        moveTo(9.4f, 2.4f); horizontalLineTo(14.6f)
        moveTo(12f, 13.4f); verticalLineTo(9.6f)
    }

    /** `drop.fill`: a chance of rain or snow. */
    val Drop: ImageVector = build("Drop") {
        moveTo(12f, 3.4f)
        curveTo(9.4f, 7.4f, 6.4f, 10.6f, 6.4f, 14f)
        arcTo(5.6f, 5.6f, 0f, false, false, 17.6f, 14f)
        curveTo(17.6f, 10.6f, 14.6f, 7.4f, 12f, 3.4f)
        close()
    }

    /** `doc.fill`: a diff's binary file, a filled page with its folded corner cut out (`RichDiffCardViews.swift:229`). */
    val DocFill: ImageVector = ImageVector.Builder(
        name = "DocFill",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        path(fill = SolidColor(Color.Black), pathFillType = PathFillType.EvenOdd) {
            moveTo(6.4f, 3f)
            horizontalLineTo(13.4f)
            lineTo(18.6f, 8.2f)
            verticalLineTo(18.6f)
            arcTo(2.4f, 2.4f, 0f, false, true, 16.2f, 21f)
            horizontalLineTo(6.4f)
            arcTo(2.4f, 2.4f, 0f, false, true, 4f, 18.6f)
            verticalLineTo(5.4f)
            arcTo(2.4f, 2.4f, 0f, false, true, 6.4f, 3f)
            close()
            moveTo(13.6f, 3.4f)
            verticalLineTo(7.8f)
            horizontalLineTo(18.2f)
            close()
        }
    }.build()

    /** `plus.square`: a diff's new file (`RichDiffCardViews.swift:231`). */
    val PlusSquare: ImageVector = outline("PlusSquare", 1.9f) {
        roundSquare(3.6f, 3.6f, 16.8f, 3.4f)
        moveTo(12f, 8.4f); verticalLineTo(15.6f)
        moveTo(8.4f, 12f); horizontalLineTo(15.6f)
    }

    /** `minus.square`: a diff's deleted file (`RichDiffCardViews.swift:232`). */
    val MinusSquare: ImageVector = outline("MinusSquare", 1.9f) {
        roundSquare(3.6f, 3.6f, 16.8f, 3.4f)
        moveTo(8.4f, 12f); horizontalLineTo(15.6f)
    }

    /** `arrow.right.square`: a diff's renamed file (`RichDiffCardViews.swift:233`). */
    val ArrowRightSquare: ImageVector = outline("ArrowRightSquare", 1.9f) {
        roundSquare(3.6f, 3.6f, 16.8f, 3.4f)
        moveTo(8.2f, 12f); horizontalLineTo(15.6f)
        moveTo(12.6f, 9f); lineTo(15.6f, 12f); lineTo(12.6f, 15f)
    }

    /** `ellipsis.circle`: a diff sheet's More menu (`RichDiffCardViews.swift:517`). */
    val EllipsisCircle: ImageVector = outlineWithFill(
        name = "EllipsisCircle",
        width = 1.9f,
        stroke = { circle(12f, 12f, 8.6f) },
        fill = {
            dot(8.2f, 12f, 1.2f)
            dot(12f, 12f, 1.2f)
            dot(15.8f, 12f, 1.2f)
        },
    )

    /** `text.word.spacing`: the Wrap Lines toggle, two lines and their double arrow (`RichDiffCardViews.swift:503`). */
    val TextWordSpacing: ImageVector = outline("TextWordSpacing", 1.9f) {
        moveTo(4.6f, 6.2f); horizontalLineTo(19.4f)
        moveTo(4.6f, 17.8f); horizontalLineTo(19.4f)
        moveTo(7.2f, 12f); horizontalLineTo(16.8f)
        moveTo(9.4f, 9.8f); lineTo(7.2f, 12f); lineTo(9.4f, 14.2f)
        moveTo(14.6f, 9.8f); lineTo(16.8f, 12f); lineTo(14.6f, 14.2f)
    }

    /** `play.circle.fill`: the play button of an audio row (`RichMediaCardViews.swift:431-437`). */
    val PlayCircleFill: ImageVector = ImageVector.Builder(
        name = "PlayCircleFill",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        path(
            fill = SolidColor(Color.Black),
            pathFillType = PathFillType.EvenOdd,
        ) {
            circle(12f, 12f, 8.6f)
            moveTo(10f, 8.3f)
            lineTo(16.4f, 12f)
            lineTo(10f, 15.7f)
            close()
        }
    }.build()

    /** `play.fill`: the badge over a video's still (`RichMediaCardViews.swift:114-120`). */
    val Play: ImageVector = build("Play") {
        moveTo(9.2f, 6.6f)
        lineTo(18f, 12f)
        lineTo(9.2f, 17.4f)
        close()
    }

    /** `waveform`: an audio item with no cover (`RichMediaCardViews.swift:405-412`). */
    val Waveform: ImageVector = outline("Waveform", 1.9f) {
        moveTo(5.2f, 10.2f); verticalLineTo(13.8f)
        moveTo(8.6f, 7.4f); verticalLineTo(16.6f)
        moveTo(12f, 4.8f); verticalLineTo(19.2f)
        moveTo(15.4f, 7.4f); verticalLineTo(16.6f)
        moveTo(18.8f, 10.2f); verticalLineTo(13.8f)
    }

    // ---- Review cards (Plan 2 Task 2.6 slice E, iOS Conduit/Cards/RichReviewCardViews.swift) ----

    /** `checkmark`: a picked option's tick (`RichReviewCardViews.swift:451`). */
    val Checkmark: ImageVector = outline("Checkmark", 2.2f) {
        moveTo(4.8f, 12.6f); lineTo(9.8f, 17.6f); lineTo(19.2f, 6.4f)
    }

    /** `forward.circle`: a decision skipped, a ring around a right arrow (`RichReviewCardViews.swift:363, 399`). */
    val ForwardCircle: ImageVector = outline("ForwardCircle", 1.7f) {
        circle(12f, 12f, 8.6f)
        moveTo(9.6f, 8.1f); lineTo(13.5f, 12f); lineTo(9.6f, 15.9f)
    }

    /** `pencil.circle.fill`: a decision changed, a disc with the pencil cut out (`RichReviewCardViews.swift:398`). */
    val PencilCircleFill: ImageVector = ImageVector.Builder(
        name = "PencilCircleFill",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        path(
            fill = SolidColor(Color.Black),
            pathFillType = PathFillType.EvenOdd,
        ) {
            circle(12f, 12f, 8.4f)
            moveTo(7.9f, 16.4f)
            lineTo(8.5f, 13.3f)
            lineTo(14.9f, 6.9f)
            lineTo(17.4f, 9.4f)
            lineTo(11f, 15.8f)
            close()
        }
    }.build()

    /** `hand.tap`: a hand with its finger tapping, for a quick pick (`RichReviewCardViews.swift:329`). */
    val HandTap: ImageVector = outline("HandTap", 1.7f) {
        // The index finger and the palm's left edge under it.
        moveTo(10.2f, 12.4f); verticalLineTo(4.6f)
        arcTo(1.7f, 1.7f, 0f, false, true, 13.6f, 4.6f)
        verticalLineTo(11.4f)
        // The thumb, and the palm's right edge closing under the fingers.
        moveTo(13.6f, 8.6f); lineTo(16.2f, 10.4f)
        arcTo(2.4f, 2.4f, 0f, false, true, 18.2f, 12.8f)
        verticalLineTo(15.2f)
        arcTo(5.4f, 5.4f, 0f, false, true, 12.8f, 20.6f)
        horizontalLineTo(10.6f)
        arcTo(2.4f, 2.4f, 0f, false, true, 8.2f, 18.2f)
        verticalLineTo(12.4f)
        // The tap's arc above the finger.
        moveTo(16.4f, 3.4f)
        arcTo(4.6f, 4.6f, 0f, false, true, 20.6f, 7.6f)
    }

    /** `rectangle.split.2x1`: a rectangle split in two, for a review (`RichReviewCardViews.swift:329`). */
    val RectangleSplit: ImageVector = outline("RectangleSplit", 1.8f) {
        moveTo(3.2f, 5.8f)
        horizontalLineTo(20.8f)
        verticalLineTo(18.2f)
        horizontalLineTo(3.2f)
        close()
        moveTo(12f, 5.8f); verticalLineTo(18.2f)
    }

    /** `arrow.up.left.and.arrow.down.right`: an option opening full screen (`RichReviewCardViews.swift:437`). */
    val Expand: ImageVector = outline("Expand", 2f) {
        moveTo(13.4f, 10.6f); lineTo(4.8f, 2.4f)
        moveTo(4.8f, 8.2f); verticalLineTo(2.4f); horizontalLineTo(10.6f)
        moveTo(10.6f, 13.4f); lineTo(19.2f, 21.6f)
        moveTo(13.4f, 21.6f); horizontalLineTo(19.2f); verticalLineTo(15.8f)
    }

    /** `iphone`: the review sheet's page at a phone's width (`RichReviewCardViews.swift:499`). */
    val Iphone: ImageVector = outline("Iphone", 1.7f) {
        moveTo(8.4f, 2.8f); horizontalLineTo(15.6f)
        arcTo(2f, 2f, 0f, false, true, 17.6f, 4.8f)
        verticalLineTo(19.2f)
        arcTo(2f, 2f, 0f, false, true, 15.6f, 21.2f)
        horizontalLineTo(8.4f)
        arcTo(2f, 2f, 0f, false, true, 6.4f, 19.2f)
        verticalLineTo(4.8f)
        arcTo(2f, 2f, 0f, false, true, 8.4f, 2.8f)
        close()
        moveTo(10.6f, 4.9f); horizontalLineTo(13.4f)
    }

    /** `ipad`: the review sheet's page at a tablet's width (`RichReviewCardViews.swift:500`). */
    val Ipad: ImageVector = outline("Ipad", 1.7f) {
        moveTo(6.6f, 2.8f); horizontalLineTo(17.4f)
        arcTo(1.6f, 1.6f, 0f, false, true, 19f, 4.4f)
        verticalLineTo(19.6f)
        arcTo(1.6f, 1.6f, 0f, false, true, 17.4f, 21.2f)
        horizontalLineTo(6.6f)
        arcTo(1.6f, 1.6f, 0f, false, true, 5f, 19.6f)
        verticalLineTo(4.4f)
        arcTo(1.6f, 1.6f, 0f, false, true, 6.6f, 2.8f)
        close()
    }

    /** `desktopcomputer`: the review sheet's page at a desktop's width (`RichReviewCardViews.swift:501`). */
    val Desktop: ImageVector = outline("Desktop", 1.7f) {
        moveTo(3.2f, 4.4f)
        horizontalLineTo(20.8f)
        verticalLineTo(15.4f)
        horizontalLineTo(3.2f)
        close()
        moveTo(12f, 15.4f); verticalLineTo(19.6f)
        moveTo(8.4f, 19.6f); horizontalLineTo(15.6f)
    }

    /** Inward diagonal arrows for resetting zoom (`Show Whole Screen`). */
    val Collapse: ImageVector = outline("Collapse", 2f) {
        moveTo(4f, 4f); lineTo(10f, 10f)
        moveTo(10f, 5.5f); verticalLineTo(10f); horizontalLineTo(5.5f)
        moveTo(20f, 20f); lineTo(14f, 14f)
        moveTo(14f, 18.5f); verticalLineTo(14f); horizontalLineTo(18.5f)
    }

    /** Curved return arrow for handing control back to the bot. */
    val HandBack: ImageVector = outline("HandBack", 1.9f) {
        moveTo(9f, 7f); lineTo(4.5f, 11f); lineTo(9f, 15f)
        moveTo(4.5f, 11f); horizontalLineTo(14.5f)
        arcTo(4.5f, 4.5f, 0f, false, true, 14.5f, 20f)
        horizontalLineTo(11f)
    }

    /** Keyboard outline for toggling the full-screen type bar. */
    val Keyboard: ImageVector = outline("Keyboard", 1.8f) {
        roundRect(2.5f, 5.5f, 19f, 13f, 2.2f)
        moveTo(6f, 9.5f); horizontalLineTo(7.5f)
        moveTo(10.2f, 9.5f); horizontalLineTo(11.7f)
        moveTo(14.3f, 9.5f); horizontalLineTo(15.8f)
        moveTo(17.5f, 9.5f); horizontalLineTo(18.5f)
        moveTo(7.5f, 14.5f); horizontalLineTo(16.5f)
    }

    /** Open eye outline for revealing masked typing. */
    val Eye: ImageVector = outline("Eye", 1.8f) {
        eyeAlmond()
        circle(12f, 12f, 2.7f)
    }

    /** Crossed eye outline for hiding typing. */
    val EyeOff: ImageVector = outline("EyeOff", 1.8f) {
        eyeAlmond()
        moveTo(4f, 4f); lineTo(20f, 20f)
    }

    private fun PathBuilder.eyeAlmond() {
        moveTo(2.5f, 12f)
        curveTo(5.2f, 7.2f, 8.4f, 5.5f, 12f, 5.5f)
        curveTo(15.6f, 5.5f, 18.8f, 7.2f, 21.5f, 12f)
        curveTo(18.8f, 16.8f, 15.6f, 18.5f, 12f, 18.5f)
        curveTo(8.4f, 18.5f, 5.2f, 16.8f, 2.5f, 12f)
        close()
    }

    /** Isometric box outline for sandbox image switch. */
    val PackageBox: ImageVector = outline("PackageBox", 1.8f) {
        moveTo(12f, 3f); lineTo(20.5f, 7.5f); verticalLineTo(16.5f)
        lineTo(12f, 21f); lineTo(3.5f, 16.5f); verticalLineTo(7.5f); close()
        moveTo(3.5f, 7.5f); lineTo(12f, 12f); lineTo(20.5f, 7.5f)
        moveTo(12f, 12f); verticalLineTo(21f)
    }

    private fun PathBuilder.roundRect(x: Float, y: Float, width: Float, height: Float, radius: Float) {
        moveTo(x + radius, y)
        horizontalLineTo(x + width - radius)
        arcTo(radius, radius, 0f, false, true, x + width, y + radius)
        verticalLineTo(y + height - radius)
        arcTo(radius, radius, 0f, false, true, x + width - radius, y + height)
        horizontalLineTo(x + radius)
        arcTo(radius, radius, 0f, false, true, x, y + height - radius)
        verticalLineTo(y + radius)
        arcTo(radius, radius, 0f, false, true, x + radius, y)
        close()
    }

    /** A five-pointed star: its ten corners, alternating outer and inner. */
    private fun PathBuilder.star(cx: Float, cy: Float, outer: Float, inner: Float) {
        for (index in 0 until 10) {
            val angle = Math.toRadians((-90 + index * 36).toDouble())
            val radius = if (index % 2 == 0) outer else inner
            val x = cx + (radius * kotlin.math.cos(angle)).toFloat()
            val y = cy + (radius * kotlin.math.sin(angle)).toFloat()
            if (index == 0) moveTo(x, y) else lineTo(x, y)
        }
        close()
    }

    private fun PathBuilder.roundSquare(x: Float, y: Float, size: Float, radius: Float) {
        moveTo(x + radius, y)
        horizontalLineTo(x + size - radius)
        arcTo(radius, radius, 0f, false, true, x + size, y + radius)
        verticalLineTo(y + size - radius)
        arcTo(radius, radius, 0f, false, true, x + size - radius, y + size)
        horizontalLineTo(x + radius)
        arcTo(radius, radius, 0f, false, true, x, y + size - radius)
        verticalLineTo(y + radius)
        arcTo(radius, radius, 0f, false, true, x + radius, y)
        close()
    }

    private fun PathBuilder.tickRow(x: Float, y: Float) {
        moveTo(x, y)
        lineTo(x + 1.8f, y + 1.8f)
        lineTo(x + 4.6f, y - 2f)
        moveTo(9f, y)
        horizontalLineTo(20.4f)
    }

    private fun PathBuilder.circle(cx: Float, cy: Float, r: Float) {
        moveTo(cx + r, cy)
        arcTo(r, r, 0f, true, true, cx - r, cy)
        arcTo(r, r, 0f, true, true, cx + r, cy)
        close()
    }

    private fun PathBuilder.dot(cx: Float, cy: Float, r: Float = 2f) {
        moveTo(cx - r, cy); arcTo(r, r, 0f, false, true, cx + r, cy); arcTo(r, r, 0f, false, true, cx - r, cy); close()
    }

    /** An eye: a small upright oval, taller than it is wide. */
    private fun PathBuilder.eye(cx: Float, cy: Float) {
        val rx = 1.15f
        val ry = 1.35f
        moveTo(cx, cy - ry)
        curveTo(cx + rx * 1.33f, cy - ry * 0.5f, cx + rx * 1.33f, cy + ry * 0.5f, cx, cy + ry)
        curveTo(cx - rx * 1.33f, cy + ry * 0.5f, cx - rx * 1.33f, cy - ry * 0.5f, cx, cy - ry)
        close()
    }

    /** A quote mark: two slanted ticks, its head on (x, y), its foot at y + height. */
    private fun PathBuilder.quoteMark(x: Float, y: Float, height: Float, gap: Float) {
        val lean = height * 0.3f
        moveTo(x, y)
        lineTo(x - lean, y + height)
        moveTo(x + gap, y)
        lineTo(x + gap - lean, y + height)
    }

    private fun build(name: String, block: PathBuilder.() -> Unit): ImageVector =
        ImageVector.Builder(
            name = name,
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f,
        ).apply {
            path(fill = SolidColor(Color.Black), pathBuilder = block)
        }.build()

    /** A stroked (outline) icon, as SF Symbols draws at regular weight. */
    private fun outline(
        name: String,
        width: Float,
        block: PathBuilder.() -> Unit,
    ): ImageVector =
        ImageVector.Builder(
            name = name,
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f,
        ).apply {
            path(
                stroke = SolidColor(Color.Black),
                strokeLineWidth = width,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
                pathBuilder = block,
            )
        }.build()

    /**
     * A stroked icon with filled parts, as SF Symbols fills an eye or an
     * arrowhead: the stroke is drawn first, the fill over it.
     */
    private fun outlineWithFill(
        name: String,
        width: Float,
        stroke: PathBuilder.() -> Unit,
        fill: PathBuilder.() -> Unit,
    ): ImageVector =
        ImageVector.Builder(
            name = name,
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f,
        ).apply {
            path(
                stroke = SolidColor(Color.Black),
                strokeLineWidth = width,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
                pathBuilder = stroke,
            )
            path(
                fill = SolidColor(Color.Black),
                pathFillType = PathFillType.NonZero,
                pathBuilder = fill,
            )
        }.build()
}
