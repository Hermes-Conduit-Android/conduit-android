package app.conduit.android.launch

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import app.conduit.android.data.AttachmentStaging
import app.conduit.android.data.ChatDeviceSettings
import app.conduit.android.data.DiagLog
import app.conduit.android.data.StageResult
import app.conduit.android.data.attachmentSizeClass
import app.conduit.android.data.tr
import app.conduit.android.data.trf

/**
 * Turns the system share sheet's ACTION_SEND / ACTION_SEND_MULTIPLE into a
 * [ShareDraft] (iOS share extension: ConduitShareExtension +
 * `ShareDraftCollector`). The files are copied into the composer's staging
 * folder at once, because the sender's read permission ends with this
 * activity. Nothing is sent: the draft waits in a new chat's composer.
 */
object ShareIntentReader {
    fun isShare(intent: Intent?): Boolean =
        intent?.action == Intent.ACTION_SEND || intent?.action == Intent.ACTION_SEND_MULTIPLE

    /** Call off the main thread (it copies files). Null when the intent carries nothing usable. */
    fun read(context: Context, intent: Intent): ShareDraft? {
        if (!isShare(intent)) return null
        val uris = ArrayList<Uri>()
        @Suppress("DEPRECATION")
        when (intent.action) {
            Intent.ACTION_SEND ->
                intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let { uris += it }
            else ->
                intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { uris += it }
        }
        // Some apps put the file only in the clip.
        val clip: ClipData? = intent.clipData
        if (uris.isEmpty() && clip != null) {
            for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { uris += it }
        }
        val content = ShareDraftBuilder.build(
            subject = intent.getStringExtra(Intent.EXTRA_SUBJECT) ?: intent.getStringExtra(Intent.EXTRA_TITLE),
            text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString(),
            uris = uris.map { it.toString() },
        )
        if (content.text.isEmpty() && content.uris.isEmpty()) return null

        val staged = ArrayList<app.conduit.android.data.Attachment>()
        val problems = ArrayList<String>()
        val limitMegabytes = ChatDeviceSettings.attachmentLimitMegabytes()
        for (uri in content.uris) {
            when (val result = AttachmentStaging.stage(context, Uri.parse(uri), limitMegabytes)) {
                is StageResult.Staged -> {
                    DiagLog.record("attach", "Staged ${attachmentSizeClass(result.attachment.byteCount)}")
                    staged += result.attachment
                }
                is StageResult.TooLarge -> {
                    DiagLog.record("attach", "TooLarge >=8MB")
                    problems += result.message
                }
                is StageResult.Failed -> {
                    DiagLog.record("attach", "Failed unknown")
                    problems += result.message
                }
            }
        }
        if (content.droppedFiles > 0) {
            problems += trf("%s more files were left out.", content.droppedFiles.toString()) + " " +
                trf("One share can carry %s files.", ShareDraftLimits.MAXIMUM_ATTACHMENTS.toString())
        }
        if (content.textWasCut) {
            problems += trf("The text was cut to its first %s characters.", ShareDraftLimits.MAXIMUM_TEXT_CHARACTERS.toString())
        }
        if (content.text.isEmpty() && staged.isEmpty()) {
            // Everything failed; the reasons are the message.
            return ShareDraft("", emptyList(), problems.ifEmpty { listOf(tr("There's nothing here Conduit can add to a chat.")) })
        }
        return ShareDraft(content.text, staged, problems)
    }
}
