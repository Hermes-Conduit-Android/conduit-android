package app.conduit.android.ui

import android.os.CancellationSignal
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import app.conduit.android.data.CopyOutcome
import app.conduit.android.data.PickedFile
import app.conduit.android.data.WorkspaceApi
import app.conduit.android.data.WorkspacePaths
import app.conduit.android.data.abandonable
import app.conduit.android.data.isWorkspaceRefusal
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.data.workspaceChangeMessage
import app.conduit.android.net.DashboardHttpException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/** One upload at a time in the whole app, since each empties the folder of copies first. */
private val oneAtATime = Mutex()

internal fun uploadMoved(): String = tr("The remaining files weren't uploaded, since the folder or connection changed.")

/**
 * Picked files going up into [folder] of [target], one after another (iOS `WorkspaceExplorer.upload`).
 * What is wrong with one file skips it. Any other failure ends the upload, as it would meet the next file too.
 */
internal class WorkspaceUpload(
    val target: WorkspaceTarget,
    private val folder: String,
    val total: Int,
    private val copies: File,
    private val activeDashboard: () -> String?,
) {
    /** The file going up, counted from 1. */
    var current by mutableIntStateOf(1)
        private set

    /** The host may have been sent a file, so the folder has to be read again. */
    var reachedHost = false
        private set
    private var uploaded = 0
    private var moved = false
    private val problems = mutableListOf<String>()

    /** The files with no outcome yet. */
    private val waiting = ArrayDeque<PickedFile>()

    suspend fun run(picked: List<(CancellationSignal) -> PickedFile>) = oneAtATime.withLock {
        withContext(Dispatchers.IO) {
            // A copy is left behind when Android ends the app during an upload.
            copies.deleteRecursively()
            copies.mkdirs()
        }
        waiting += abandonable { signal -> picked.map { it(signal) } }
        while (waiting.isNotEmpty()) {
            moved = activeDashboard() != target.dashboard
            if (moved) break
            current = total - waiting.size + 1
            if (!send(waiting.first())) break
        }
    }

    /** Sends [file] once. False when the ones after it shouldn't be tried. */
    private suspend fun send(file: PickedFile): Boolean {
        val name = file.name ?: return skip(tr(UNREADABLE))
        if (!WorkspacePaths.isExactName(name)) {
            return skip(trf("“%s” can't be used as a name on your Hermes host. Rename the file and try again.", name))
        }
        if ((file.size ?: 0) > WorkspaceApi.MAX_UPLOAD_BYTES) return skip(tooLarge(name))
        val copy = File(copies, UUID.randomUUID().toString())
        var sending = false
        try {
            when (file.copyTo(copy, WorkspaceApi.MAX_UPLOAD_BYTES)) {
                CopyOutcome.TooLarge -> return skip(tooLarge(name))
                CopyOutcome.Failed -> return skip("$name: ${tr(UNREADABLE)}")
                CopyOutcome.Copied -> Unit
            }
            target.api.upload(target.root, folder, name, copy, target.profile) { sending = true }
            uploaded++
            waiting.removeFirst()
            return true
        } catch (t: CancellationException) {
            if (sending) skip(unconfirmed(name))
            throw t
        } catch (t: Throwable) {
            val status = (t as? DashboardHttpException)?.status
            skip(
                when {
                    sending && !isWorkspaceRefusal(t) -> unconfirmed(name)
                    status == 413 ->
                        trf("%s is larger than your server takes in one upload. If Hermes is behind a proxy, raise the proxy's upload limit.", name)
                    else -> "$name: ${workspaceChangeMessage(t)}"
                },
            )
            return sending && status in FILE_REFUSALS
        } finally {
            reachedHost = reachedHost || sending
            copy.delete()
        }
    }

    /** Settles the first waiting file with [problem]. */
    private fun skip(problem: String): Boolean {
        problems += problem
        waiting.removeFirst()
        return true
    }

    /** What didn't go up and why, or null when everything did. */
    fun summary(): WorkspaceNotice? {
        val lines = problems + listOfNotNull(
            if (moved) uploadMoved()
            else waiting.takeIf { it.isNotEmpty() }?.let { left -> trf("Not uploaded: %s", left.joinToString { it.name ?: "?" }) },
        )
        if (uploaded == total) return null
        // Without a line, it was stopped before the files' names were read.
        return WorkspaceNotice(trf("Uploaded %s of %s", uploaded, total), lines.joinToString("\n\n").ifEmpty { tr("Stopped") })
    }

    private fun tooLarge(name: String) = trf("%s is too large to upload. Files up to 25 MB can be uploaded.", name)

    private fun unconfirmed(name: String) =
        "$name: ${tr("Hermes didn't confirm this")}. ${tr("It may have been done. Check the folder before you try again.")}"

    private companion object {
        const val UNREADABLE = "This file couldn't be opened."

        /** Answers to an upload that are about its file: no permission or a name for keys, a taken name, and its size. */
        val FILE_REFUSALS = setOf(403, 409, 413)
    }
}
