package app.conduit.android.data

import app.conduit.android.proto.BotChatLookupRow
import app.conduit.android.proto.BotChatResolution
import app.conduit.android.proto.BotChatResolver
import app.conduit.android.proto.BotProfile
import kotlinx.coroutines.TimeoutCancellationException

/** The two gateway calls opening a Bot Chat takes (a slice of the connection). */
interface BotChatGateway {
    suspend fun find(profile: String): List<BotChatLookupRow>?
    suspend fun create(profile: String): String?
}

/**
 * Opens a bot's ONE forever chat (iOS `AppState+OpenChat`, `openBotChat`):
 * look it up by title, open it if confirmed, and create it only once its
 * absence is confirmed. A title collision means another writer won: adopt
 * the winner, never fork.
 */
class BotChatOpener(private val gateway: BotChatGateway) {

    /** The stored id of the chat to open, or a failure the person can read. */
    suspend fun open(bot: BotProfile): Result<String> {
        val rows = lookup(bot.name) ?: return Result.failure(LookupFailed())
        return when (val decision = BotChatResolver.resolve(rows, bot.canonicalSessionId).getOrElse { return Result.failure(it) }) {
            is BotChatResolution.OpenExisting -> Result.success(decision.resumeId)
            BotChatResolution.Create -> create(bot)
        }
    }

    private suspend fun create(bot: BotProfile): Result<String> {
        val stored = try {
            gateway.create(bot.name)
        } catch (e: TimeoutCancellationException) {
            // A call Hermes didn't answer in time failed; it is a cancellation only by type.
            return Result.failure(e)
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (BotChatResolver.isTitleCollision(e)) return adopt(bot)
            return Result.failure(e)
        }
        // A create that named no stored id is found by its title instead.
        return if (stored != null) Result.success(stored) else adopt(bot)
    }

    /** Re-runs the authoritative lookup and opens the winner. */
    private suspend fun adopt(bot: BotProfile): Result<String> {
        val rows = lookup(bot.name) ?: return Result.failure(LookupFailed())
        val canonical = rows.firstOrNull { it.isCanonicalTitle() }
            ?: return Result.failure(LookupFailed())
        return Result.success(canonical.resumeTargetId)
    }

    private suspend fun lookup(profile: String): List<BotChatLookupRow>? = try {
        gateway.find(profile)
    } catch (_: TimeoutCancellationException) {
        null
    } catch (e: kotlin.coroutines.cancellation.CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }

    class LookupFailed : Exception(tr("This bot's chat could not be looked up. Try again."))
}
