package app.conduit.android.ui

import android.os.CancellationSignal
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.conduit.android.data.PickedFile
import app.conduit.android.data.WorkspaceApi
import app.conduit.android.data.WorkspaceDocument
import app.conduit.android.data.WorkspaceFailure
import app.conduit.android.data.WorkspacePaths
import app.conduit.android.data.WorkspaceTextCache
import app.conduit.android.data.isWorkspaceRefusal
import app.conduit.android.data.tr
import app.conduit.android.data.workspaceChangeMessage
import app.conduit.android.net.DashboardHttpException
import app.conduit.android.proto.WorkspaceEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Where a change goes, taken when it starts: switching dashboard, profile or folder never redirects it. */
class WorkspaceTarget(
    val api: WorkspaceApi,
    val dashboard: String?,
    val profile: String,
    val root: String,
    /** [root] as the host names it: the root may be a link or `~`. */
    val top: String = root,
) {

    /** Whether the host would read [entry]'s path, and the folder around it, as they are. */
    fun canChange(entry: WorkspaceEntry): Boolean =
        listOf(root, entry.path, WorkspacePaths.parent(entry.path).orEmpty()).all(WorkspacePaths::isExact)

    /** Whether [entry] can go to another folder too, where the host reads its name again. */
    fun canCarry(entry: WorkspaceEntry): Boolean = canChange(entry) && WorkspacePaths.isExact(entry.name)

    /** [entry]'s date and then its bytes, so the date is never newer than the text. Null when it is gone. */
    internal suspend fun read(entry: WorkspaceEntry, maxBytes: Int = Int.MAX_VALUE): HostFile? {
        val folder = WorkspacePaths.parent(entry.path) ?: throw WorkspaceFailure(tr(WorkspaceApi.MALFORMED))
        val listing = api.list(root, folder, profile, WorkspaceApi.CALL_TIMEOUT_MS)
        val row = listing.entries.firstOrNull { !it.isDirectory && it.name == entry.name }
        if (row == null && listing.fromPlugin) {
            if (listing.truncated) throw WorkspaceFailure(tr("This folder has too many items for Conduit to find the file in it."))
            return null
        }
        val modified = row?.modified ?: throw WorkspaceFailure(tr(WorkspaceApi.MALFORMED))
        if ((row.size ?: 0) > maxBytes) throw WorkspaceFailure(tr(TOO_LARGE))
        val bytes = api.fileBytes(entry.path, profile)
        if (bytes.size > maxBytes) throw WorkspaceFailure(tr(TOO_LARGE))
        if (row.size != null && row.size != bytes.size.toLong()) {
            throw WorkspaceFailure(tr("This file changed while Conduit was reading it. Try again."))
        }
        return HostFile(bytes, modified)
    }

    private companion object {
        const val TOO_LARGE = "Too large to open on this phone"
    }
}

/** A file's bytes on the host, and a date no newer than them. */
internal class HostFile(val bytes: ByteArray, val modified: Double)

/** A question about one entry, with the target and row it was asked for. */
sealed interface WorkspaceDialog {
    val target: WorkspaceTarget

    class Create(override val target: WorkspaceTarget, val folder: String, val isDirectory: Boolean) : WorkspaceDialog
    class Rename(override val target: WorkspaceTarget, val entry: WorkspaceEntry) : WorkspaceDialog
    class Move(override val target: WorkspaceTarget, val entry: WorkspaceEntry) : WorkspaceDialog {
        /** The folder the sheet shows, which is where Move Here moves to. */
        var folder by mutableStateOf(target.top)
            internal set
    }
    class Delete(override val target: WorkspaceTarget, val entry: WorkspaceEntry) : WorkspaceDialog
}

/** The file in the viewer; without a [target] it can only be read. */
data class WorkspaceViewing(
    val entry: WorkspaceEntry,
    val target: WorkspaceTarget?,
    /** Opened from a search, whose row may be out of date: only the host's own answer shows. */
    val fromSearch: Boolean = false,
    /** The line to show first, counted from 1. */
    val line: Int? = null,
    /** The host's own search counts lines as Python does. One over SSH, whose matches have no date, only at "\n". */
    val pythonLines: Boolean = line != null && entry.modified != null,
)

/** An entry to paste, with the target it was copied from. */
private class WorkspaceCopied(val entry: WorkspaceEntry, val target: WorkspaceTarget)

class WorkspaceNotice(val title: String, val message: String)

/** Something under [root] changed, or may have, so its open folders are read again. [found]: not by the user. */
class WorkspaceChange(val root: String, val succeeded: Boolean, val found: Boolean = false)

/**
 * The Folder screen's changes for one dashboard and profile. They live here
 * rather than in the screen so a draft, an open question and a running change
 * outlive a rotation or a screen opened on top. Process death loses them.
 */
class WorkspaceEditsViewModel(
    private val cache: WorkspaceTextCache?,
    private val activeDashboard: () -> String?,
) : ViewModel() {
    var dialog by mutableStateOf<WorkspaceDialog?>(null)
        private set
    /** Why the host refused the name in [dialog]. */
    var dialogError by mutableStateOf<String?>(null)
        private set
    var busy by mutableStateOf(false)
        private set
    var notice by mutableStateOf<WorkspaceNotice?>(null)
        private set
    var change by mutableStateOf<WorkspaceChange?>(null)
        private set
    var viewing by mutableStateOf<WorkspaceViewing?>(null)
        private set
    var preparing by mutableStateOf(false)
        private set
    internal var editor by mutableStateOf<WorkspaceEditor?>(null)
        private set
    /** The upload that runs, for its dialog. */
    internal var upload by mutableStateOf<WorkspaceUpload?>(null)
        private set
    private var uploadJob: Job? = null
    /** Where the files being picked go: taken when the picker opens. */
    private var pickingFor: Pair<WorkspaceTarget, String>? = null
    private var preparation: Job? = null
    private var copied by mutableStateOf<WorkspaceCopied?>(null)

    fun ask(question: WorkspaceDialog) {
        if (busy) return
        dialogError = null
        dialog = question
    }

    /** Shows [folder] in the open Move sheet. */
    fun browse(folder: String) {
        val asked = dialog as? WorkspaceDialog.Move ?: return
        if (busy) return
        dialogError = null
        asked.folder = folder
    }

    fun dismissDialog() {
        if (!busy) dialog = null
    }

    fun dismissNotice() {
        notice = null
    }

    fun changeSeen() {
        change = null
    }

    fun view(entry: WorkspaceEntry, target: WorkspaceTarget?, fromSearch: Boolean = false, line: Int? = null) {
        viewing = WorkspaceViewing(entry, target, fromSearch, line)
    }

    fun say(title: String, message: String) {
        notice = WorkspaceNotice(title, message)
    }

    fun closeViewer() {
        preparation?.cancel()
        viewing = null
    }

    fun copy(entry: WorkspaceEntry, target: WorkspaceTarget) {
        copied = WorkspaceCopied(entry, target)
    }

    /** What was copied, when it can be pasted into [folder]: under the same root, and never a folder into itself. */
    fun pasteable(target: WorkspaceTarget, folder: String): WorkspaceEntry? = copied?.takeIf {
        val from = it.target
        from.dashboard == target.dashboard && from.profile == target.profile && from.root == target.root &&
            !(it.entry.isDirectory && WorkspacePaths.isIn(folder, it.entry.path))
    }?.entry

    /** Copies [entry] beside itself, or into [folder]. */
    fun duplicate(target: WorkspaceTarget, entry: WorkspaceEntry, folder: String? = null) =
        perform(target) { target.api.duplicate(target.root, entry, folder, target.profile) }

    /** Files are about to be picked for [folder]. */
    fun pickFor(target: WorkspaceTarget, folder: String) {
        pickingFor = target to folder
    }

    /** Uploads what was picked, through copies in [copies]. Leaving the screen for good stops it. */
    fun upload(picked: List<(CancellationSignal) -> PickedFile>, copies: File) {
        val into = pickingFor
        pickingFor = null
        if (picked.isEmpty()) return
        if (into == null || busy) {
            // Android ended the app while the picker was open.
            notice = WorkspaceNotice(tr("Couldn't do that"), uploadMoved())
            return
        }
        busy = true
        val running = WorkspaceUpload(into.first, into.second, picked.size, copies, activeDashboard)
        upload = running
        uploadJob = viewModelScope.launch {
            try {
                running.run(picked)
            } finally {
                notice = running.summary()
                if (running.reachedHost) change = WorkspaceChange(running.target.root, succeeded = notice == null)
                upload = null
                busy = false
            }
        }
    }

    fun stopUpload() {
        uploadJob?.cancel()
    }

    /** Answers the open [dialog]; [rawName] is what was typed, unused by a move or a delete. */
    fun confirm(rawName: String = "") {
        val asked = dialog ?: return
        val api = asked.target.api
        val root = asked.target.root
        val profile = asked.target.profile
        when (asked) {
            is WorkspaceDialog.Delete -> perform(asked.target, asked.entry) { api.delete(root, asked.entry, profile) }
            is WorkspaceDialog.Move -> {
                val folder = asked.folder
                if (!WorkspacePaths.canMove(asked.entry.path, folder)) return
                perform(asked.target, asked.entry) { api.move(root, asked.entry, folder, profile) }
            }
            is WorkspaceDialog.Create -> {
                val name = WorkspaceDocument.validName(rawName) ?: return
                perform(asked.target) {
                    if (asked.isDirectory) {
                        api.makeFolder(root, asked.folder, name, profile)
                    } else {
                        val made = api.makeFile(root, asked.folder, name, profile)
                            ?: WorkspaceEntry(name, asked.folder.trimEnd('/') + "/" + name, isDirectory = false)
                        // A copy of an earlier file there would pass for this one.
                        forget(asked.target, made)
                        view(made, asked.target)
                        edit()
                    }
                }
            }
            is WorkspaceDialog.Rename -> {
                val name = WorkspaceDocument.validName(rawName) ?: return
                if (name == asked.entry.name) return dismissDialog()
                val folder = WorkspacePaths.parent(asked.entry.path) ?: return
                perform(asked.target, asked.entry) { api.rename(root, asked.entry, folder, name, profile) }
            }
        }
    }

    /** Sends one change, once. Whatever comes of it, the folders are read again; [gone] is what it takes away. */
    private fun perform(target: WorkspaceTarget, gone: WorkspaceEntry? = null, send: suspend () -> Unit) {
        if (busy) return
        busy = true
        dialogError = null
        viewModelScope.launch {
            var failure: Throwable? = null
            try {
                send()
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                failure = t
            }
            val refused = failure != null && isWorkspaceRefusal(failure)
            val taken = gone?.takeIf { !refused }
            if (taken != null && viewing?.entry?.path?.let { WorkspacePaths.isIn(it, taken.path) } == true) closeViewer()
            if (taken != null && copied?.entry?.path?.let { WorkspacePaths.isIn(it, taken.path) } == true) copied = null
            when {
                failure == null -> dialog = null
                refused && dialog != null && dialog !is WorkspaceDialog.Delete -> dialogError = workspaceChangeMessage(failure)
                else -> {
                    dialog = null
                    notice = if (refused) WorkspaceNotice(tr("Couldn't do that"), workspaceChangeMessage(failure))
                    else WorkspaceNotice(tr("Hermes didn't confirm this"), tr("It may have been done. Check the folder before you try again."))
                }
            }
            change = WorkspaceChange(target.root, succeeded = failure == null)
            busy = false
            // Last: a folder's copies are looked for in the whole cache.
            taken?.let { forget(target, it) }
        }
    }

    /** Opens the viewed file's editor on what the host has now, never on the text shown. */
    fun edit() {
        val shown = viewing ?: return
        val target = shown.target ?: return
        if (preparing || editor != null) return
        preparing = true
        preparation = viewModelScope.launch {
            try {
                val host = target.read(shown.entry, WorkspaceDocument.MAX_BYTES) ?: throw WorkspaceFailure(fileGone())
                val document = WorkspaceDocument.decode(host.bytes)
                editor = document?.let { WorkspaceEditor(target, shown.entry, it, host) }
                catchUp(target, shown.entry, host)
                if (document == null) {
                    throw WorkspaceFailure(tr("Only plain UTF-8 text with one kind of line ending can be edited here."))
                }
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                notice = WorkspaceNotice(tr("This file couldn't be opened for editing."), workspaceChangeMessage(t))
            } finally {
                preparing = false
            }
        }
    }

    fun save(replacing: Boolean = false) {
        val open = editor ?: return
        viewModelScope.launch {
            val saved = open.save(replacing) ?: return@launch catchUp(open.target, open.entry, open.latest)
            forget(open.target, saved)
            // Another file may have been opened meanwhile.
            if (viewing?.entry?.path == saved.path) viewing = viewing?.copy(entry = saved, target = open.target)
            change = WorkspaceChange(open.target.root, succeeded = true)
            // Words typed during the save stay open as a draft of their own.
            if (editor === open && !open.hasChanges) editor = null
        }
    }

    /** Leaves the editor, asking first when words would be lost. A running save finishes first. */
    fun closeEditor(discarding: Boolean = false) {
        val open = editor ?: return
        if (open.saving) return
        if (open.hasChanges && !discarding) open.confirmsDiscard = true else editor = null
    }

    /**
     * Gives the viewer and the folder the size and date of [host], just read by
     * the editor, so the viewer doesn't take its older copy for current. That
     * copy stays for offline, unless it passes for [host] with another text.
     */
    private suspend fun catchUp(target: WorkspaceTarget, entry: WorkspaceEntry, host: HostFile) {
        val now = entry.copy(size = host.bytes.size.toLong(), modified = host.modified)
        val copy = withContext(Dispatchers.IO) { cache?.load(target.profile, now.path, now.size, now.modified) }
        if (copy != null && !copy.truncated && copy.text != String(host.bytes)) forget(target, now)
        val shown = viewing
        if (shown?.entry?.path != now.path || shown.entry == now) return
        viewing = shown.copy(entry = now, target = target)
        // A search's row lacks a size, and over SSH a date: that alone is no change.
        if (shown.entry.run { copy(size = size ?: now.size, modified = modified ?: now.modified) } == now) return
        change = WorkspaceChange(target.root, succeeded = true, found = true)
    }

    /** Drops the cached text of [entry]. The cache isn't split by dashboard, so another one's is left alone. */
    private suspend fun forget(target: WorkspaceTarget, entry: WorkspaceEntry) {
        if (cache == null || activeDashboard() != target.dashboard) return
        withContext(Dispatchers.IO) {
            if (entry.isDirectory) cache.removeUnder(target.profile, entry.path) else cache.remove(target.profile, entry.path)
        }
    }
}

private fun fileGone(): String = tr("This file is no longer on your Hermes host.")
private fun notSaved(): String = tr("Couldn't save the file. Try again.")
private fun notConfirmed(): String = tr("Hermes didn't confirm the save. Your text is still here.")

/** One file's draft, always saved to the [target] it was opened from. */
internal class WorkspaceEditor(
    val target: WorkspaceTarget,
    val entry: WorkspaceEntry,
    private val document: WorkspaceDocument,
    /** What the host was last known to hold; its date guards the next save. */
    private var base: HostFile,
) {
    val text = TextFieldState(document.text, TextRange.Zero)

    /** The host's file as last read, whether or not the draft builds on it. */
    var latest = base
        private set

    /** The text the host holds, or null once the user chose to replace someone else's. */
    private var savedText by mutableStateOf<String?>(document.text)

    val hasChanges: Boolean get() = savedText?.contentEquals(text.text) != true

    var saving by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    /** Another version found on the host, waiting for Replace It or Keep Editing. */
    var conflict by mutableStateOf<HostFile?>(null)
        private set
    var confirmsDiscard by mutableStateOf(false)

    fun keepEditing() {
        conflict = null
        confirmsDiscard = false
    }

    /** Sends the draft once, and returns the saved file's row; null when it wasn't saved. */
    suspend fun save(replacing: Boolean): WorkspaceEntry? {
        if (saving) return null
        if (replacing) {
            // The date just read, so a third version asks again.
            base = conflict ?: return null
            savedText = null
        }
        if (!hasChanges) return null
        conflict = null
        error = null
        saving = true
        val typed = text.text.toString()
        val content = document.encode(typed)
        val sent = content.toByteArray()
        return try {
            // Dates on an SSH host are whole seconds, so the text itself is compared before it is replaced.
            base = look(sent, notSaved()) ?: return null
            if (!base.bytes.contentEquals(sent)) base = send(content, sent) ?: return null
            latest = base
            savedText = typed
            entry.copy(size = sent.size.toLong(), modified = base.modified)
        } finally {
            saving = false
        }
    }

    /** Sends [content] once, and checks on the host whatever isn't a clear yes or no. Null when it wasn't saved. */
    private suspend fun send(content: String, sent: ByteArray): HostFile? {
        var failure: Throwable? = null
        val saved = try {
            target.api.save(target.root, entry.path, content, base.modified, target.profile)
        } catch (t: CancellationException) {
            throw t
        } catch (t: Throwable) {
            failure = t
            null
        }
        val conflicted = (failure as? DashboardHttpException)?.status == 409
        if (failure != null && isWorkspaceRefusal(failure) && !conflicted) {
            error = workspaceChangeMessage(failure)
            return null
        }
        saved?.takeIf { it.size == sent.size.toLong() }?.modified?.let { return HostFile(sent, it) }
        val host = look(sent, notConfirmed()) ?: return null
        if (host.bytes.contentEquals(sent)) return host
        // Still the old text. Without a refusal the save may yet land.
        base = host
        error = if (conflicted) notSaved() else notConfirmed()
        return null
    }

    /**
     * The host's file when it holds [sent] or still the text of [base], with its
     * date now. Else null, and [error] or [conflict] says why; [unread] is the error for a failed read.
     */
    private suspend fun look(sent: ByteArray, unread: String): HostFile? {
        val host = try {
            target.read(entry)
        } catch (t: CancellationException) {
            throw t
        } catch (_: Throwable) {
            error = unread
            return null
        }
        if (host != null) latest = host
        when {
            host == null -> error = fileGone()
            host.bytes.contentEquals(sent) || host.bytes.contentEquals(base.bytes) -> return host
            else -> conflict = host
        }
        return null
    }
}
