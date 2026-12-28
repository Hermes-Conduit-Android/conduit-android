package app.conduit.android.data

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.Base64
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * An agent's HTML file drawn in a message: the file's own text, its size
 * limits, and the page it is drawn in. Ported from iOS `HTMLPreviewPage`
 * (`HTMLPreviewBlock.swift:638-781`) and the reading around it
 * (`HTMLPreviewBlock.swift:308-373, 689-699`).
 *
 * The page runs the file's own scripts, since charts need them, but it keeps
 * nothing (no storage survives the page), can't reach the app beyond
 * reporting its height, and can't navigate: a tapped link opens in the
 * browser instead.
 */
object HtmlPreviewDocument {

    /** Larger files get the file card rather than a page (`HTMLPreviewBlock.swift:672`). */
    const val maxDocumentBytes = 4 * 1024 * 1024

    /** The base64 a data URL may carry for the gateway's 16 MB read (`DataURLLimits.swift:4-5`). */
    const val maxDecodedDataUrlBytes = 16 * 1024 * 1024
    val maxBase64Characters = ((maxDecodedDataUrlBytes + 2) / 3) * 4

    /** The room a page takes before it has measured itself (`HTMLPreviewBlock.swift:663`). */
    const val placeholderHeight = 280f

    /** The height an inline page lays out in (its `100vh`) (`HTMLPreviewBlock.swift:667`). */
    const val inlineViewportHeight = 640f
    const val minimumInlineHeight = 60f

    /** The tallest a page draws in a message (`HTMLPreviewBlock.swift:670`). */
    const val maximumInlineHeight = 900f

    /**
     * The page can draw anything and load images, media, styles and scripts
     * from anywhere, but can't send data off with fetch, XHR, sockets, beacons
     * or forms, or load frames, workers or plug-ins that would run outside
     * this policy. A policy in the file itself only adds limits; it can't lift
     * these (`HTMLPreviewBlock.swift:657`).
     */
    const val contentSecurityPolicy =
        "connect-src data: blob:; frame-src 'none'; worker-src 'none'; object-src 'none'; form-action 'none'; base-uri 'none'"

    /** The app listens for the inline page's height and nothing else (`HTMLPreviewBlock.swift:644, 660`). */
    const val heightBridgeName = "ConduitBridge"

    /** What a published page's `window.hermes.storage` calls ([storageScript]); a `::preview` file has none. */
    const val storageBridgeName = "ConduitPageStorage"

    private val htmlExpression = Regex("""\.(?:html?|xhtml)$""", RegexOption.IGNORE_CASE)
    private val headTag = Regex("""<head(\s[^>]*)?>""", RegexOption.IGNORE_CASE)
    private val htmlTag = Regex("""<html(\s[^>]*)?>""", RegexOption.IGNORE_CASE)
    private val doctype = Regex("""^[\t\n\f\r ]*<!doctype[^>]*>""", RegexOption.IGNORE_CASE)
    private val bodyClose = Regex("""</body""", RegexOption.IGNORE_CASE)

    /** Whether the file draws in place; anything else gets a file card (`TranscriptDirectives.swift:100-102`). */
    fun isHtml(path: String): Boolean = htmlExpression.containsMatchIn(path)

    /** A file's name from its path (`TranscriptDirectives.swift:258-260`). */
    fun fileName(path: String): String =
        path.split('/', '\\').lastOrNull { it.isNotEmpty() } ?: path

    /** The height of a message's page, within what a message shows (`HTMLPreviewBlock.swift:674-676`). */
    fun clampedInlineHeight(height: Float): Float =
        min(maximumInlineHeight, max(minimumInlineHeight, ceil(height.toDouble()).toFloat()))

    /** A page sized by the screen lays out at a phone's height, never the card's room (`HTMLPreviewBlock.swift:678-680`). */
    fun inlineLayoutHeight(room: Float): Float = max(inlineViewportHeight, room)

    /** Whether a page is taller than a message shows, so its foot fades (`HTMLPreviewBlock.swift:682-685`). */
    fun isCutInline(height: Float): Boolean = ceil(height.toDouble()).toFloat() > maximumInlineHeight

    /**
     * A base64 data URL within the gateway's bound: a `data:` header saying
     * `;base64`, and no more encoded characters than 16 MB decodes to
     * (`DataURLLimits.swift:12-22`).
     */
    fun isBoundedBase64DataUrl(value: String): Boolean {
        val comma = value.indexOf(',')
        if (comma < 0) return false
        val header = value.substring(0, comma).lowercase()
        if (!header.startsWith("data:") || !header.contains(";base64")) return false
        val count = value.substring(comma + 1).toByteArray(Charsets.UTF_8).size
        return count in 0..maxBase64Characters
    }

    /**
     * The file's text from the dashboard's data URL, or nil when it isn't a
     * readable text file of a sensible size (`HTMLPreviewBlock.swift:689-699`).
     */
    fun decodedDocument(dataUrl: String): String? {
        val comma = dataUrl.indexOf(',')
        if (comma < 0) return null
        val encoded = dataUrl.substring(comma + 1)
        // Too large is told from the encoded length, before decoding.
        if (encoded.toByteArray(Charsets.UTF_8).size > ((maxDocumentBytes + 2) / 3) * 4) return null
        if (!isBoundedBase64DataUrl(dataUrl)) return null
        val data = try {
            Base64.getDecoder().decode(encoded)
        } catch (e: IllegalArgumentException) {
            return null
        }
        if (data.isEmpty() || data.size > maxDocumentBytes) return null
        // UTF-8 only: iOS' String(data:encoding:.utf8) fails on invalid bytes,
        // where Kotlin's String(bytes, UTF_8) would replace them and draw
        // garbage instead of falling back to the card.
        val text = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(data))
                .toString()
        } catch (e: CharacterCodingException) {
            return null
        }
        return text.takeIf { it.isNotBlank() }
    }

    /**
     * The page around an agent's HTML: the theme first (so the file's own
     * styles win), then the scripts that report its height and stand in for
     * Desktop's `window.hermes` (`HTMLPreviewBlock.swift:701-719`). With
     * [storage], `window.hermes` can also save, and is there before the
     * file's own scripts run, since a page reads what it saved as it loads.
     */
    fun framed(document: String, theme: HtmlPreviewTheme, storage: Boolean = false, fileToken: String = ""): String {
        val prelude = themePrelude(theme)
        val withPrelude = when {
            headTag.containsMatchIn(document) -> insertAfter(document, headTag.find(document)!!.range.last + 1, prelude)
            htmlTag.containsMatchIn(document) -> insertAfter(document, htmlTag.find(document)!!.range.last + 1, prelude)
            doctype.containsMatchIn(document) -> insertAfter(document, doctype.find(document)!!.range.last + 1, prelude)
            else -> prelude + document
        }
        val scripts = bridgeScript(if (storage) "" else HERMES_SCRIPT)
        val lastBodyClose = bodyClose.findAll(withPrelude).lastOrNull()
        val page = if (lastBodyClose != null) {
            insertBefore(withPrelude, lastBodyClose.range.first, scripts)
        } else {
            withPrelude + scripts
        }
        return withPolicyFirst(page, if (storage) storageScript(fileToken) else "")
    }

    /**
     * The policy goes before anything of the file's but a leading doctype
     * (moving that would change how the page lays out), so no script of the
     * file's runs before it (`HTMLPreviewBlock.swift:721-729`). [script] comes right after it.
     */
    private fun withPolicyFirst(page: String, script: String): String {
        val policy = """<meta http-equiv="Content-Security-Policy" content="$contentSecurityPolicy">""" + script
        val found = doctype.find(page) ?: return policy + page
        return insertAfter(page, found.range.last + 1, policy)
    }

    /**
     * The page fits the phone's width, follows the app's look, and sits on the
     * message with no margin or background of its own unless the file sets
     * them (`HTMLPreviewBlock.swift:736-742`).
     */
    private fun themePrelude(theme: HtmlPreviewTheme): String {
        val scheme = if (theme.light) "light" else "dark"
        val background = "transparent"
        return """<meta name="viewport" content="width=device-width,initial-scale=1"><style>:root{color-scheme:$scheme;--foreground:${theme.foreground};--muted-foreground:${theme.mutedForeground};--accent:${theme.accent};--border:${theme.border};--card:${theme.card};--ui-text-tertiary:var(--muted-foreground);--ui-accent:var(--accent);--ui-stroke-tertiary:var(--border);--ui-bg-card:var(--card)}html,body{margin:0;padding:0;background:$background;color:var(--foreground);font-family:-apple-system,BlinkMacSystemFont,sans-serif;-webkit-text-size-adjust:100%}</style>"""
    }

    /**
     * `window.hermes.send` exists so a Desktop widget's buttons don't throw;
     * Conduit doesn't send widget prompts, so it answers that the prompt
     * wasn't delivered, as Desktop does when no composer takes it
     * (`HTMLPreviewBlock.swift:744-753`). The page measures itself with a
     * ResizeObserver and reports only a changed height, the one message the
     * app takes.
     */
    private fun bridgeScript(hermes: String): String {
        return """<script>(function(){$hermes var last=0;function measure(){var b=document.body;if(!b)return 0;var bottom=0;for(var i=0;i<b.children.length;i++){var r=b.children[i].getBoundingClientRect();if(r.width===0&&r.height===0)continue;var s=getComputedStyle(b.children[i]);bottom=Math.max(bottom,r.bottom+window.scrollY+(parseFloat(s.marginBottom)||0));}return Math.ceil(bottom||b.scrollHeight);}function post(){var h=measure();if(h>0&&Math.abs(h-last)>1){last=h;try{window.$heightBridgeName.reportHeight(h)}catch(e){}}}if(typeof ResizeObserver==='function'){var o=new ResizeObserver(post);o.observe(document.documentElement);if(document.body)o.observe(document.body);}addEventListener('load',post);setTimeout(post,250);setTimeout(post,1500);post();})()</script>"""
    }

    /**
     * `window.hermes.storage` for a published page: get, set, remove and keys,
     * each a Promise. A call goes to the app with a number, and the app
     * answers it through `__conduitPage` with JSON text.
     * Ids carry the document they came from, so an answer to a page since
     * loaded again (its colors changed) settles nothing in the new one.
     */
    private fun storageScript(fileToken: String): String =
        """<script>(function(){
        $HERMES_SCRIPT
        var waiting={},opening,next=0,doc=Math.random().toString(36).slice(2);
        function call(op,key,value){
          return new Promise(function(resolve,reject){
            var id=doc+(++next);
            waiting[id]=[resolve,reject];
            window.$storageBridgeName.call(id,op,String(key),value)
          })
        }
        window.__conduitPage=function(id,ok,json){
          if(opening===id)opening=null;
          var w=waiting[id];delete waiting[id];if(!w)return;
          if(ok)w[0](JSON.parse(json));else w[1](new Error(JSON.parse(json)))
        };
        window.hermes.storage={
          get:function(k){return call('get',k,null)},
          set:function(k,v){var s=JSON.stringify(v);return s===undefined?Promise.reject(new TypeError('value must be JSON')):call('set',k,s)},
          remove:function(k){return call('remove',k,null)},
          keys:function(){return call('keys','',null)}
        };
        var route='$fileRoute$fileToken/',click;
        var phase=Function.call.bind(Object.getOwnPropertyDescriptor(Event.prototype,'eventPhase').get);
        document.currentScript.remove();
        addEventListener('click',function(e){if(e.isTrusted)click=e},true);
        window.hermes.openFile=function(path){
          return new Promise(function(resolve,reject){
            if(opening)throw new Error('Another file is already open');
            if(!click||!click.isTrusted||!phase(click))throw new Error('Tap to open a file');
            if(typeof path!=='string'||!path)throw new TypeError('Expected a file path');
            var id=doc+(++next),url=route+id+'?'+encodeURIComponent(path);
            click=null;opening=id;
            waiting[id]=[resolve,reject];
            location.href=url
          })
        }
        })()</script>"""

    const val fileRoute = "conduit-file://open/"

    private const val HERMES_SCRIPT =
        "window.hermes={maxLength:500,send:function(){return Promise.resolve({ok:false,error:'undelivered'})}};"

    private fun insertAfter(text: String, index: Int, insertion: String): String =
        text.substring(0, index) + insertion + text.substring(index)

    private fun insertBefore(text: String, index: Int, insertion: String): String =
        text.substring(0, index) + insertion + text.substring(index)

    /** The colors handed to the page under the names Hermes tells agents to use (`HTMLPreviewBlock.swift:483-509`). */
    data class HtmlPreviewTheme(
        val light: Boolean,
        val foreground: String,
        val mutedForeground: String,
        val accent: String,
        val border: String,
        val card: String,
    )
}
