package app.conduit.android.ui.render

import app.conduit.android.data.tr

/** An Inbox feed report's body as Conduit may draw it: blocks that fetch nothing, or its text. */
internal sealed interface ReportBody {
    data class Blocks(val blocks: List<MarkdownBlock>) : ReportBody
    data class Plain(val text: String) : ReportBody

    companion object {
        private const val MAX_INLINE_CHARS = 16_000
        private const val MAX_PIECES = 1_500
        private const val MAX_COLUMNS = 40

        /**
         * Up to 64K from anyone with the feed's token; what would stall a phone to lay out stays text.
         * Of long code and tables only the page they show first counts ([LongText]).
         */
        fun of(body: String): ReportBody {
            // Before parsing: a table pads every row to its header's width.
            if (body.lineSequence().any { line -> line.count { it == '|' } > MAX_COLUMNS + 1 }) return Plain(body)
            val blocks = MarkdownDocumentParser.parse(body).map(::withoutPictures)
            return if (pieces(blocks) > MAX_PIECES) Plain(body) else Blocks(blocks)
        }

        /** A picture is a link to it, named by its words. */
        private fun withoutPictures(block: MarkdownBlock): MarkdownBlock = when (block) {
            is MarkdownBlock.Image -> MarkdownBlock.Paragraph("[${block.alt.ifBlank { tr("Image") }}](${block.url})")
            is MarkdownBlock.BlockQuote -> block.copy(blocks = block.blocks.map(::withoutPictures))
            is MarkdownBlock.Details -> block.copy(blocks = block.blocks.map(::withoutPictures))
            else -> block
        }

        private fun pieces(blocks: List<MarkdownBlock>): Int = blocks.sumOf { block ->
            when (block) {
                is MarkdownBlock.Heading -> weight(block.text)
                is MarkdownBlock.Paragraph -> weight(block.text)
                is MarkdownBlock.ListBlock -> block.items.sumOf { weight(it.text) }
                is MarkdownBlock.BlockQuote -> 1 + pieces(block.blocks)
                is MarkdownBlock.Details -> weight(block.summary) + pieces(block.blocks)
                // A card, and lines that cost far less than a paragraph each.
                is MarkdownBlock.CodeBlock -> 3 + LongText.shown(block.code).count { it == '\n' } / 4
                is MarkdownBlock.Table -> if (block.headers.size > MAX_COLUMNS || cutShort(block)) MAX_PIECES + 1 else minOf(block.rows.size, LongText.pageRows(block.headers.size)) + 1
                else -> 1
            }
        }

        /** A table cell is drawn only so far; a report with a longer one stays text, whole. */
        private fun cutShort(table: MarkdownBlock.Table): Boolean =
            (table.rows.asSequence() + sequenceOf(table.headers)).any { row -> row.any { it.length > LongText.MAX_CELL_CHARS } }

        private fun weight(text: String): Int = if (text.length > MAX_INLINE_CHARS) MAX_PIECES + 1 else 1
    }
}
