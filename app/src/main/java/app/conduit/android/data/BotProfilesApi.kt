package app.conduit.android.data

import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.net.dashboardErrorMessage
import app.conduit.android.proto.BotProfile
import app.conduit.android.data.BotCategories
import app.conduit.android.proto.BotRosterParse
import app.conduit.android.proto.BotRosterSnapshot
import app.conduit.android.proto.StarterFaces
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** One gateway call, unscoped (every `profiles.*` write names its profile in `name`). */
fun interface BotRpc {
    suspend fun call(method: String, params: JsonObject?, timeoutMs: Long): JsonElement
}

/**
 * The `profiles.*` calls of Bot management (iOS `HermesClient` "Bot management",
 * HermesClient.swift:3027-3275). Every call is sent UNSCOPED, like
 * `profiles.list`: the dashboard's own profile context must never redirect a
 * write meant for another bot.
 */
class BotProfilesApi(
    private val rpc: BotRpc,
    /** `DELETE /api/profiles/{name}` on the dashboard (the route Desktop's delete uses). */
    private val deleteProfile: suspend (String) -> Unit = { throw UnsupportedOperationException() },
) {
    /** Profile config writes wait their turn, as iOS' `ProfileConfigWriteQueue`. */
    private val writeQueue = Mutex()

    suspend fun roster(): BotRosterSnapshot? = BotRosterParse.roster(rpc.call("profiles.list", null, DEFAULT_MS))

    /** `profiles.create`. A cloning create copies the source's config, so it can take longer. */
    suspend fun create(params: JsonObject): JsonElement = rpc.call("profiles.create", params, 60_000)

    /** `setup.runtime_check`: whether the profile's sessions can reach a model. Null when the gateway lacks it. */
    suspend fun runtimeCheck(profile: String): JsonElement? = try {
        rpc.call("setup.runtime_check", buildJsonObject { put("profile", profile) }, 30_000)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    /** `profiles.describe`: the editor snapshot. */
    suspend fun describe(name: String): BotProfileDetails {
        val result = rpc.call("profiles.describe", buildJsonObject { put("name", name) }, DEFAULT_MS)
        return BotProfileDetails.parse(result) ?: throw java.io.IOException("Hermes sent a profile the app can't read.")
    }

    /** `profiles.configure` model pin; [confirmed] resends a pick the gateway first answered with `confirm_required`. */
    suspend fun configureModel(name: String, provider: String, model: String, confirmed: Boolean): JsonElement =
        writeQueue.withLock {
            val params = buildJsonObject {
                put("name", name)
                put("provider", provider)
                put("model", model)
                if (confirmed) put("confirm_expensive_model", true)
            }
            rpc.call("profiles.configure", params, DEFAULT_MS)
        }

    /**
     * `profiles.configure`. Sections are independent; the answer's `applied`
     * reports each. [expectedMetaRevision] turns the ui_meta write into a
     * compare-and-swap against the roster snapshot it was built from.
     */
    suspend fun configure(
        name: String,
        botMeta: JsonObject? = null,
        expectedMetaRevision: Int? = null,
        description: String? = null,
        soul: String? = null,
        sections: JsonObject = JsonObject(emptyMap()),
    ): JsonElement = writeQueue.withLock {
        val params = buildJsonObject {
            sections.forEach { (key, value) -> put(key, value) }
            put("name", name)
            if (botMeta != null) {
                put("ui_meta", buildJsonObject { put(BotManagement.UI_META_KEY, botMeta) })
                if (expectedMetaRevision != null) {
                    put("ui_meta_expected_revisions", buildJsonObject { put(BotManagement.UI_META_KEY, expectedMetaRevision) })
                }
            }
            if (description != null) put("description", description)
            if (soul != null) put("soul", soul)
        }
        rpc.call("profiles.configure", params, DEFAULT_MS)
    }

    /** `profiles.get_asset` for the bot's avatar. Null when it has none. */
    suspend fun avatar(name: String): ByteArray? {
        val result = rpc.call(
            "profiles.get_asset",
            buildJsonObject {
                put("name", name)
                put("asset", BotManagement.AVATAR_ASSET)
            },
            DEFAULT_MS,
        )
        return BotAvatarImage.imageData(result)
    }

    /** `profiles.set_asset`: stores the avatar PNG, or clears it when null. */
    suspend fun setAvatar(name: String, png: ByteArray?) {
        val data = png?.let(BotAvatarImage::dataUrl)
        val params = buildJsonObject {
            put("name", name)
            put("asset", BotManagement.AVATAR_ASSET)
            if (data != null) put("data", data) else put("clear", true)
        }
        rpc.call("profiles.set_asset", params, data?.let { PictureUpload.uploadTimeoutMs(it.length) } ?: DEFAULT_MS)
    }

    suspend fun delete(name: String) = deleteProfile(name)

    companion object {
        const val DEFAULT_MS = 30_000L
    }
}

/**
 * Create, edit, duplicate, pin, hide and delete (iOS `AppState+BotMode`
 * `createBot`, `updateBot`, `duplicateBot`, `setBotPinned`, `setBotHidden`,
 * `deleteBot`). The look and picture of a new bot are best-effort: the bot
 * exists either way and Edit can finish the job, so their failures come back
 * as a warning, not a failure.
 */
class BotManager(
    private val api: BotProfilesApi,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** `profiles.describe` for the editor. */
    suspend fun describe(name: String): BotProfileDetails = api.describe(name)

    /** The profile id a new bot named [name] gets, and whether it is valid and free. */
    fun newBotSlug(name: String, takenNames: List<String>): Triple<String, Boolean, Boolean> {
        val slug = BotProfileSlug.slug(name)
        val taken = takenNames.any { it.equals(slug, ignoreCase = true) }
        return Triple(slug, BotProfileSlug.isValid(slug), taken)
    }

    /** The first starter face none of [bots] wears (iOS `StarterFaces.nextFree`). */
    fun nextStarterFace(bots: List<BotProfile>): Int {
        val worn = bots.mapNotNull { StarterFaces.storedFace(it.botMeta) ?: it.starterFace }.toSet()
        var next = 0
        while (next in worn) next++
        return next
    }

    suspend fun createBot(
        draft: BotEditorDraft,
        roster: List<BotProfile>,
        profileNames: List<String>,
        serverInjectsProtocol: Boolean,
    ): BotSaveResult {
        val (slug, valid, taken) = newBotSlug(draft.name, roster.map { it.name } + profileNames)
        if (!valid) return BotSaveResult.Failed(tr("Give the bot a name with at least one letter or number."))
        if (taken) return BotSaveResult.Failed(trf("A profile named %s already exists.", slug))
        // The face New Bot showed, taken before anything waits.
        val face = draft.face ?: nextStarterFace(roster)
        val title = BotProfileSlug.title(draft.name)
        val description = draft.description.trim()
        val soul = BotSoul.compose(slug, title, description, draft.soul, serverInjectsProtocol, roster)
        val createParams = BotCreateRequest.params(slug, description, soul, draft)
        val modelPinned: Boolean
        try {
            val created = api.create(createParams)
            modelPinned = BotCreateRequest.modelPinned(createParams, created)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return BotSaveResult.Failed(trf("Could not create the bot: %s", dashboardErrorMessage(e)))
        }
        // The picture goes first so ui_meta only claims a photo the asset store holds.
        var photoSaved = true
        if (draft.newAvatarPng != null) photoSaved = tryStoreAvatar(slug, draft.newAvatarPng)
        val meta = linkedMapOf<String, JsonElement>("created" to JsonPrimitive(clock()))
        if (title.isNotEmpty()) meta["title"] = JsonPrimitive(title)
        if (draft.color != null) {
            meta["color"] = JsonPrimitive(draft.color)
            meta["custom"] = JsonPrimitive(true)
        }
        // Its starter face, so every phone shows the same one, and the face's
        // color for Desktop's initial when no color was picked.
        meta[StarterFaces.META_KEY] = JsonPrimitive(face)
        // The Category, its id settled on a fresh read so it reuses one another client just made.
        if (draft.category != null) {
            val among = try { api.roster()?.bots } catch (e: CancellationException) { throw e } catch (e: Exception) { null } ?: roster
            BotCategories.editPatch(null, draft.category, among)?.forEach { (k, v) -> if (v != null) meta[k] = v }
        }
        if (draft.color == null) meta["color"] = JsonPrimitive(StarterFaces.face(face).hex)
        if (draft.newAvatarPng != null && photoSaved) {
            meta["imageKind"] = JsonPrimitive("photo")
            meta["custom"] = JsonPrimitive(true)
        }
        // Skills, tools and MCP picks staged from the Start From profile ride
        // the same write; the profile holds the source's set already.
        var sections = JsonObject(emptyMap())
        val edited = draft.capabilities
        val baseline = draft.capabilitiesBaseline
        if (edited != null && baseline != null) {
            val params = BotCapabilities.configureParams(baseline, edited)
            // Skipping the bundled skills leaves nothing to toggle.
            sections = if (draft.noSkills) JsonObject(params - "disabled_skills") else params
        }
        var lookSaved = true
        var capabilitiesSaved = true
        try {
            val result = api.configure(slug, botMeta = JsonObject(meta), sections = sections)
            lookSaved = BotMetaWriteOutcome.of(result) != BotMetaWriteOutcome.Failed
            capabilitiesSaved = BotConfigureSections.failed(result, BotCapabilities.appliedSections(sections)).isEmpty()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            lookSaved = false
            capabilitiesSaved = sections.isEmpty()
        }
        var reasoningSaved = true
        draft.reasoningToSave?.let { reasoningSaved = setReasoning(slug, it) }
        // The introduction is a real model turn: a bot with no usable model skips it.
        val needsModel = BotRuntimeCheck.needsModel(api.runtimeCheck(slug))
        val warnings = mutableListOf<String>()
        if (!lookSaved || !photoSaved) {
            warnings += tr("The bot was created, but its picture or look was not saved. Edit the bot to try again.")
        }
        if (!modelPinned) warnings += tr("The model was not saved.")
        if (!capabilitiesSaved) warnings += tr("The skills, tools or MCP choices were not saved.")
        if (!reasoningSaved) warnings += tr("The reasoning was not saved.")
        if (needsModel) {
            warnings += tr("No model is ready for this bot yet, so it skipped its introduction. Edit the bot and pick a model.")
        }
        return BotSaveResult.Saved(warnings.joinToString(" ").ifEmpty { null }, needsModel)
    }

    /**
     * Saves an edit. Ordering keeps ui_meta's `imageKind` (what Desktop renders
     * from) from ever claiming a photo the asset store lacks: a new picture is
     * uploaded before `imageKind = photo` is written, and a removal deletes the
     * asset only after `imageKind = shape` is confirmed.
     */
    suspend fun updateBot(bot: BotProfile, draft: BotEditorDraft, loaded: BotProfileDetails?): BotSaveResult {
        val problems = mutableListOf<String>()
        var uploaded = false
        if (draft.newAvatarPng != null) {
            uploaded = tryStoreAvatar(bot.name, draft.newAvatarPng)
            if (!uploaded) problems += tr("The picture was not saved.")
        }
        val removing = draft.newAvatarPng == null && draft.removesAvatar
        val patch = linkedMapOf<String, JsonElement?>()
        val title = draft.name.trim()
        if (title != bot.botTitle.orEmpty().trim()) patch["title"] = if (title.isEmpty()) null else JsonPrimitive(title)
        if (draft.color != bot.appearanceColor) {
            patch["color"] = draft.color?.let(::JsonPrimitive)
            patch["custom"] = JsonPrimitive(true)
        }
        val face = draft.face
        if (face != null && face != StarterFaces.storedFace(bot.botMeta)) patch[StarterFaces.META_KEY] = JsonPrimitive(face)
        val changesNameOrColor = patch.isNotEmpty()
        // The Category the person left: its id settled on a fresh read, as Bots Home files a bot.
        if (BotCategories.clean(draft.category) != bot.category?.name) {
            val among = try { api.roster()?.bots } catch (e: CancellationException) { throw e } catch (e: Exception) { null }
            BotCategories.editPatch(bot.category, draft.category, among.orEmpty())?.let { patch.putAll(it) }
        }
        if (uploaded) {
            patch["imageKind"] = JsonPrimitive("photo")
            patch["custom"] = JsonPrimitive(true)
        } else if (removing) {
            patch["imageKind"] = JsonPrimitive("shape")
        }
        val originalDescription = loaded?.description ?: bot.profileDescription
        val description = draft.description.trim()
        val descriptionChanged = description != originalDescription.trim()
        // SOUL is only editable once `profiles.describe` answered, so an
        // unloaded editor can never blank a bot's personality.
        val soulChanged = loaded?.let { draft.soul != it.soul } ?: false
        val sections = if (loaded != null && draft.capabilities != null) {
            BotCapabilities.configureParams(loaded.capabilities, draft.capabilities)
        } else {
            JsonObject(emptyMap())
        }
        val modelChanged = loaded?.let {
            draft.provider.isNotEmpty() && draft.model.isNotEmpty() &&
                (draft.provider != it.provider || draft.model != it.model)
        } ?: false

        fun metaNotSaved(): List<String> = buildList {
            if (changesNameOrColor) add(tr("The name or color was not saved."))
            if (uploaded) add(tr("The picture was saved, but its look was not."))
            if (removing) add(tr("The picture was not removed."))
        }

        var metaPersisted = patch.isEmpty()
        if (patch.isNotEmpty() || descriptionChanged || soulChanged) {
            try {
                val result = api.configure(
                    name = bot.name,
                    botMeta = if (patch.isEmpty()) null else BotMetaPatch.merged(bot.botMeta, patch),
                    expectedMetaRevision = if (patch.isEmpty()) null else bot.botMetaRevision,
                    description = if (descriptionChanged) description else null,
                    soul = if (soulChanged) draft.soul else null,
                )
                val textSections = buildList {
                    if (descriptionChanged) add("description")
                    if (soulChanged) add("soul")
                }
                if (BotConfigureSections.failed(result, textSections).isNotEmpty()) {
                    problems += tr("The description or personality was not saved.")
                }
                if (patch.isNotEmpty()) {
                    var outcome = BotMetaWriteOutcome.of(result)
                    if (outcome == BotMetaWriteOutcome.Conflict) outcome = retryMetaWrite(bot.name, patch)
                    metaPersisted = outcome == BotMetaWriteOutcome.Persisted || outcome == BotMetaWriteOutcome.Unsupported
                    if (!metaPersisted) problems += metaNotSaved()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!uploaded) return BotSaveResult.Failed(trf("Could not save the bot: %s", dashboardErrorMessage(e)))
                // The picture already landed; only the other fields failed.
                problems += metaNotSaved()
                if (descriptionChanged || soulChanged) problems += tr("The description or personality was not saved.")
                if (sections.isNotEmpty()) problems += tr("The skills, tools or MCP choices were not saved.")
                if (modelChanged) problems += tr("The model was not saved.")
                if (draft.reasoningToSave != null) problems += tr("The reasoning was not saved.")
                return BotSaveResult.Saved(problems.joinToString(" "))
            }
        }
        if (removing && metaPersisted) {
            try {
                api.setAvatar(bot.name, null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                problems += tr("The picture was not removed.")
            }
        }
        // Skills, tools and MCP: only the sections the user changed, and only
        // once the editor loaded them from the bot itself.
        if (sections.isNotEmpty()) {
            try {
                val result = api.configure(bot.name, sections = sections)
                val applied = BotCapabilities.appliedSections(sections)
                if (BotConfigureSections.failed(result, applied).isNotEmpty()) {
                    problems += tr("The skills, tools or MCP choices were not saved.")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                problems += tr("The skills, tools or MCP choices were not saved.")
            }
        }
        draft.reasoningToSave?.let { if (!setReasoning(bot.name, it)) problems += tr("The reasoning was not saved.") }
        // The model goes last and on its own: a pick the gateway wants
        // confirmed must not hold back the rest of the save.
        if (modelChanged) {
            when (val saved = saveModel(bot.name, draft.provider, draft.model, confirmed = false)) {
                is BotSaveResult.ConfirmModel -> {
                    if (problems.isNotEmpty()) {
                        problems += tr("The model was not saved.")
                        return BotSaveResult.Saved(problems.joinToString(" "))
                    }
                    return saved
                }
                is BotSaveResult.Saved -> saved.warning?.let { problems += it }
                is BotSaveResult.Failed -> problems += saved.message
            }
        }
        return BotSaveResult.Saved(problems.joinToString(" ").ifEmpty { null })
    }

    /** Pins the bot's own model; a guarded pick comes back as [BotSaveResult.ConfirmModel] until resent [confirmed]. */
    suspend fun saveModel(name: String, provider: String, model: String, confirmed: Boolean): BotSaveResult = try {
        val result = api.configureModel(name, provider, model, confirmed)
        val message = BotModelConfirmation.message(result)
        when {
            message != null && !confirmed -> BotSaveResult.ConfirmModel(message)
            message != null -> BotSaveResult.Failed(tr("The model was not saved."))
            else -> BotSaveResult.Saved()
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        BotSaveResult.Failed(tr("The model was not saved."))
    }

    /** Pins or unpins a bot (ui_meta `pinned`, shared with Desktop). Null when it landed, else the message. */
    suspend fun setPinned(bot: BotProfile, pinned: Boolean): String? =
        writeFlag(bot, "pinned", pinned)

    /** Hides or shows a bot in the Bots list (ui_meta `hidden`). A hidden bot keeps working and stays mentionable. */
    suspend fun setHidden(bot: BotProfile, hidden: Boolean): String? =
        writeFlag(bot, "hidden", hidden)

    private suspend fun writeFlag(bot: BotProfile, key: String, value: Boolean): String? =
        writePatch(bot, mapOf<String, JsonElement?>(key to JsonPrimitive(value)))

    /**
     * Files [bot] under the category [name] (null: takes it out), among [roster]'s bots for the
     * id a name already has. Null when it landed or needed no write, else the message
     * (iOS `AppState.fileBot`).
     */
    suspend fun fileUnder(bot: BotProfile, name: String?, roster: List<BotProfile>): String? {
        val patch = BotCategories.editPatch(bot.category, name, roster) ?: return null
        return writePatch(bot, patch)
    }

    /**
     * Renames ([to] set) or deletes ([to] null) a category on every bot it holds, one write per
     * bot in turn; the first failure is what is said (iOS `renameBotCategory`/`deleteBotCategory`).
     */
    suspend fun refile(category: String, to: String?, roster: List<BotProfile>): String? {
        var problem: String? = null
        val name = BotCategories.clean(to)
        // One id for every bot the rename re-files, so they stay one category on Desktop too.
        val shared = name?.let { BotCategories.tag(it, roster) }
        for (bot in roster.filter { BotCategories.same(it.category?.name, category) }) {
            if (bot.category?.name == name) continue
            val failure = writePatch(bot, BotCategories.patch(shared))
            if (problem == null) problem = failure
        }
        return problem
    }

    private suspend fun writePatch(bot: BotProfile, patch: Map<String, JsonElement?>): String? {
        val failed = "Could not update ${bot.displayLabel}."
        return try {
            val result = api.configure(
                bot.name,
                botMeta = BotMetaPatch.merged(bot.botMeta, patch),
                expectedMetaRevision = bot.botMetaRevision,
            )
            var outcome = BotMetaWriteOutcome.of(result)
            if (outcome == BotMetaWriteOutcome.Conflict) outcome = retryMetaWrite(bot.name, patch)
            if (outcome == BotMetaWriteOutcome.Failed || outcome == BotMetaWriteOutcome.Conflict) failed else null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failed
        }
    }

    /** A full copy, as Desktop's `duplicateBot`. Returns the sentence to show. */
    suspend fun duplicate(bot: BotProfile, takenNames: List<String>): String {
        val name = BotDuplicate.name(bot.name, takenNames)
            ?: return trf("No free name for the copy of %s.", bot.displayLabel)
        try {
            api.create(BotDuplicate.createParams(name, bot))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return trf("Could not duplicate the bot: %s", dashboardErrorMessage(e))
        }
        // A clone copies the config, not the asset store: the photo is copied
        // first, so the look only claims one the copy holds.
        var photoCopied = !bot.hasAvatar
        if (bot.hasAvatar) {
            val png = try { api.avatar(bot.name) } catch (e: CancellationException) { throw e } catch (e: Exception) { null }
            if (png != null) photoCopied = tryStoreAvatar(name, png)
        }
        val metaSaved = try {
            BotMetaWriteOutcome.of(api.configure(name, botMeta = BotDuplicate.meta(bot, photoCopied))) != BotMetaWriteOutcome.Failed
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
        return when {
            photoCopied && metaSaved -> trf("Made %s, a full copy of %s.", name, bot.displayLabel)
            metaSaved -> trf("Made %s, a full copy of %s, but its picture was not copied.", name, bot.displayLabel)
            else -> trf("Made %s, a full copy of %s, but its look was not copied.", name, bot.displayLabel)
        }
    }

    /** Whether Conduit lets this bot be deleted: never the primary profile, nor the one this dashboard works in. */
    fun canDelete(bot: BotProfile, activeProfile: String): Boolean =
        bot.isDeletable && !bot.name.equals(activeProfile, ignoreCase = true)

    /** Deletes the bot's Hermes profile through the dashboard. Null when it is gone, else the message. */
    suspend fun delete(bot: BotProfile, activeProfile: String): String? {
        if (!canDelete(bot, activeProfile)) return tr("This profile can't be deleted from here.")
        return try {
            api.delete(bot.name)
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            trf("Could not delete %s: %s", bot.displayLabel, dashboardErrorMessage(e))
        }
    }

    /** A ui_meta write that lost a compare-and-swap, built again on a fresh roster, once. */
    private suspend fun retryMetaWrite(name: String, patch: Map<String, JsonElement?>): BotMetaWriteOutcome = try {
        val fresh = api.roster()?.bots?.firstOrNull { it.name == name } ?: return BotMetaWriteOutcome.Conflict
        BotMetaWriteOutcome.of(
            api.configure(
                name,
                botMeta = BotMetaPatch.merged(fresh.botMeta, patch),
                expectedMetaRevision = fresh.botMetaRevision,
            ),
        )
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        BotMetaWriteOutcome.Failed
    }

    private suspend fun tryStoreAvatar(name: String, png: ByteArray): Boolean = try {
        api.setAvatar(name, png)
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        false
    }

    /** The reasoning lives in the bot's config, beside its model: Hermes' `profiles.configure` takes no level. */
    private suspend fun setReasoning(name: String, level: String): Boolean = try {
        reasoningWriter?.invoke(name, level) ?: false
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        false
    }

    /**
     * Writes `agent.reasoning_effort` into the bot's config (a dashboard
     * `PUT /api/config`, as the Model page does); set by whoever builds the
     * manager with a [ProfileConfigApi].
     */
    var reasoningWriter: (suspend (String, String) -> Boolean)? = null
}
