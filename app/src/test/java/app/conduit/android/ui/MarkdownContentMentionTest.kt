package app.conduit.android.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import app.conduit.android.proto.GroupMember
import app.conduit.android.ui.render.InlineMarkdownPalette
import app.conduit.android.ui.render.InlineMarkdownParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownContentMentionTest {

    private val member = GroupMember(
        memberId = "mira",
        profile = "mira",
        handle = "mira",
        displayName = "Mira",
    )
    private val members = listOf(member)
    private val mentionColor = Color(0xFF112233)

    private val palette = InlineMarkdownPalette.create(
        textColor = Color(0xFFF5F5F7),
        accentColor = Color(0xFFE0AA47),
        attentionColor = Color(0xFFF5A63D),
        isDark = true,
        usesAccentSurface = false,
    )

    @Test
    fun mentionSpanCoversTagAtParsedOffsets() {
        val styled = AnnotatedString("hi @mira there").withMentionSpans(members, mentionColor)

        assertEquals("hi @mira there", styled.text)
        val mentionSpans = styled.spanStyles.filter {
            it.item.color == mentionColor && it.item.fontWeight == FontWeight.SemiBold
        }
        assertEquals(1, mentionSpans.size)
        assertEquals(3, mentionSpans.single().start)
        assertEquals(8, mentionSpans.single().end)
        assertEquals("@mira", styled.text.substring(mentionSpans.single().start, mentionSpans.single().end))
    }

    @Test
    fun mentionOffsetsFollowParsedTextNotSourceMarkup() {
        val parsed = InlineMarkdownParser.parse("**hi** @mira", palette)
        assertEquals("hi @mira", parsed.text)

        val styled = parsed.withMentionSpans(members, mentionColor)

        val mentionSpans = styled.spanStyles.filter {
            it.item.color == mentionColor && it.item.fontWeight == FontWeight.SemiBold
        }
        assertEquals(1, mentionSpans.size)
        assertEquals(3, mentionSpans.single().start)
        assertEquals(8, mentionSpans.single().end)
        assertEquals("@mira", styled.text.substring(mentionSpans.single().start, mentionSpans.single().end))
    }

    @Test
    fun mentionInsideCodeSpanIsNotStyled() {
        val base = AnnotatedString("hi @mira there")
        val styled = base.withMentionSpans(members, mentionColor, codeSpans = listOf(3..7))

        assertEquals("hi @mira there", styled.text)
        assertEquals(0, styled.spanStyles.size)
    }

    @Test
    fun emptyMembersAddsNoSpans() {
        val base = AnnotatedString("hi @mira there")
        val styled = base.withMentionSpans(emptyList(), mentionColor)

        assertEquals("hi @mira there", styled.text)
        assertTrue(styled.spanStyles.isEmpty())
    }
}
