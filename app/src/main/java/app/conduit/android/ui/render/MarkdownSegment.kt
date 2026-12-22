package app.conduit.android.ui.render

import app.conduit.android.data.AgentWidgetSpec
import app.conduit.android.data.MiniAppSpec

/**
 * A piece of a Markdown document after splitting into renderable segments.
 * Pure data; no Android dependencies, so it is JVM-testable.
 */
sealed interface MarkdownSegment {
    /** The original source text for this segment. */
    val raw: String

    /** Convenience kind string for tests/inspection. */
    val kind: String
}

data class TextSegment(
    val text: String,
) : MarkdownSegment {
    override val raw: String get() = text
    override val kind: String get() = "text"
    // Aliases used by various callers/tests.
    val content: String get() = text
    val code: String get() = text
    val latex: String get() = text
    val html: String get() = text
}

data class MathSegment(
    val latex: String,
    val display: Boolean = false,
) : MarkdownSegment {
    override val raw: String get() = latex
    override val kind: String get() = "math"
    val content: String get() = latex
    val text: String get() = latex
    val code: String get() = latex
    val html: String get() = latex
}

data class MermaidSegment(
    val code: String,
) : MarkdownSegment {
    override val raw: String get() = code
    override val kind: String get() = "mermaid"
    val content: String get() = code
    val text: String get() = code
    val latex: String get() = code
    val html: String get() = code
}

data class HtmlSegment(
    val html: String,
) : MarkdownSegment {
    override val raw: String get() = html
    override val kind: String get() = "html"
    val content: String get() = html
    val text: String get() = html
    val code: String get() = html
    val latex: String get() = html
}

/**
 * A video Hermes' `MEDIA:<path>` tag names (a tagged picture or file is
 * rewritten to a Markdown picture instead).
 */
data class VideoSegment(
    /** The path or URL the tag named, unresolved (the dashboard join happens at draw time). */
    val path: String,
) : MarkdownSegment {
    override val raw: String get() = path
    override val kind: String get() = "video"
    val content: String get() = path
    val text: String get() = path
    val code: String get() = path
    val html: String get() = path
    val url: String get() = path
}

/**
 * An agent-built home-screen widget spec (#365): a ```conduit-widget fence
 * whose JSON parsed into a usable [AgentWidgetSpec]. Drawn as a card with
 * "Add to home screen".
 */
data class WidgetSegment(
    val spec: AgentWidgetSpec,
    val json: String,
) : MarkdownSegment {
    override val raw: String get() = json
    override val kind: String get() = "widget"
    val content: String get() = json
    val text: String get() = json
    val code: String get() = json
    val latex: String get() = json
    val html: String get() = json
}

/**
 * An agent-built mini app: a ```conduit-app fence holding one self-contained
 * HTML page. Drawn as a card with **Open** and **Add to home screen**.
 */
data class MiniAppSegment(
    val spec: MiniAppSpec,
) : MarkdownSegment {
    override val raw: String get() = spec.html
    override val kind: String get() = "mini-app"
}

data class PreviewSegment(
    val path: String? = null,
    val html: String? = null,
) : MarkdownSegment {
    override val raw: String get() = html ?: path ?: ""
    override val kind: String get() = "preview"
    val content: String get() = raw
    val text: String get() = raw
    val code: String get() = raw
    val latex: String get() = raw
    val url: String? get() = path
}

/** A page Hermes published, drawn in place; [version] null is its newest. */
data class PageSegment(
    val id: String,
    val version: Int? = null,
) : MarkdownSegment {
    override val raw: String get() = id
    override val kind: String get() = "page"
}
