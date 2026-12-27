package app.conduit.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CreditCard
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.AutofillManager
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalAutofillManager
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.conduit.android.data.CredentialVault
import app.conduit.android.data.VaultItem
import app.conduit.android.data.VaultItemDraft
import app.conduit.android.data.VaultItemRequest
import app.conduit.android.data.VaultKind
import app.conduit.android.data.VaultSnapshot
import app.conduit.android.data.VaultSource
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.net.dashboardErrorMessage
import app.conduit.android.ui.theme.AccentButtonStyle
import app.conduit.android.ui.theme.ConduitAccentButton
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitSectionHeader
import app.conduit.android.ui.theme.ConduitSettingsCard
import app.conduit.android.ui.theme.ConduitSheetHeader
import app.conduit.android.ui.theme.ConduitSpacing
import app.conduit.android.ui.theme.ConfirmationDialog
import app.conduit.android.ui.theme.SettingsNoticeBanner
import app.conduit.android.ui.theme.SettingsSegmentedBar
import app.conduit.android.ui.theme.SettingsStatusPill
import app.conduit.android.ui.theme.SettingsSubpageScaffold
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

/**
 * Settings > Passwords & logins (iOS `CredentialVaultSettingsPage`): the logins, cards and addresses Hermes
 * signs in and fills pages with, and the password managers it may take logins from. It lists what Hermes
 * describes, never a password. What the forms hold lives in plain [remember] only: never in saved state.
 */
@Composable
fun CredentialVaultScreen(vault: CredentialVault, reconnected: Flow<Unit>, profileName: String, onBack: () -> Unit) =
    // Another dashboard or profile is another vault: nothing open or typed for this one carries over.
    key(vault.dashboard, vault.profile) { VaultPage(vault, reconnected, profileName, onBack) }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun VaultPage(vault: CredentialVault, reconnected: Flow<Unit>, profileName: String, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    var snapshot by remember { mutableStateOf(vault.kept()) }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    // What went wrong with a change, and the item or manager it was for.
    var problem by remember { mutableStateOf<Pair<String, String>?>(null) }
    // A manager Hermes was told to lock, until a list shows whether it is.
    var lockUnchecked by remember { mutableStateOf<String?>(null) }
    // Counts the reads, so one a later read overtook never lands.
    var reads by remember { mutableIntStateOf(0) }
    var adding by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<VaultItem?>(null) }
    var unlocking by remember { mutableStateOf<VaultSource?>(null) }
    var removing by remember { mutableStateOf<VaultItem?>(null) }
    // A source or item a call is out for, whose controls wait; a manager being switched shows its new state.
    val busy = remember { mutableStateMapOf<String, Boolean?>() }

    /** Whether the list shown is now the one this read. */
    suspend fun reload(): Boolean {
        val read = ++reads
        loading = true
        try {
            val answer = vault.load()
            if (read != reads) return false
            snapshot = answer
            error = null
            lockUnchecked = null
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A read that fails keeps what's shown.
            if (read == reads) error = dashboardErrorMessage(e)
            return false
        } finally {
            if (read == reads) loading = false
        }
    }

    /** Clears what went wrong before with [id], now that a form changed it. */
    fun solved(id: String) {
        if (problem?.first == id) problem = null
    }

    /** Shows a change Hermes took, even if the phone can't keep it or the read that follows fails. */
    fun show(change: (VaultSnapshot) -> VaultSnapshot) {
        snapshot = snapshot?.let(change)
    }

    /** Reads the list again after a form was sent; [id]'s controls wait for it. */
    fun readAgain(id: String? = null) {
        id?.let { busy[it] = null }
        scope.launch {
            reload()
            id?.let(busy::remove)
        }
    }

    /** Runs a change to an item or manager, then reads the vault again. What went wrong shows beside it. */
    fun run(id: String, switchingTo: Boolean? = null, change: suspend () -> (VaultSnapshot) -> VaultSnapshot, after: () -> String? = { null }) {
        if (id in busy) return
        busy[id] = switchingTo
        problem = null
        lockUnchecked = null
        scope.launch {
            val failed = try {
                show(change())
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                dashboardErrorMessage(e)
            }
            val read = reload()
            (failed ?: if (read) after() else null)?.let { problem = id to it }
            busy.remove(id)
        }
    }

    LaunchedEffect(Unit) {
        reload()
        // Again once the connection is back, for what changed meanwhile.
        reconnected.collect { reload() }
    }

    PullToRefreshBox(isRefreshing = loading && snapshot != null, onRefresh = { scope.launch { reload() } }) {
        SettingsSubpageScaffold(
            title = tr("Passwords & logins"),
            onBack = onBack,
            anchorItemKeys = mapOf(tr("Saved") to "saved", tr("Password managers") to "managers"),
        ) {
            item(key = "intro") {
                Note(trf("For the %s profile. Ask Hermes to sign in to a site and it asks you for the login once, on the spot, then signs in by itself. Passwords stay encrypted on the Hermes computer and go straight into the page: the model never sees them, and Conduit never shows them.", profileName))
            }
            item(key = "saved") { ConduitSectionHeader(tr("Saved"), horizontalPadding = 0.dp) }
            error?.let { item(key = "error") { SettingsNoticeBanner(it, isError = snapshot != null) } }
            val shown = snapshot
            if (shown == null) {
                item(key = "waiting") {
                    if (loading) {
                        CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp, color = ConduitColors.Accent)
                    } else {
                        ConduitAccentButton(tr("Try again"), { scope.launch { reload() } }, style = AccentButtonStyle.TONAL, icon = Icons.Rounded.Refresh)
                    }
                }
                return@SettingsSubpageScaffold
            }
            if (shown.items.isEmpty()) {
                item(key = "empty") {
                    Note(tr("Nothing saved yet. You don't have to add anything: Hermes asks for a login the first time it needs one. Use Add to enter one ahead of time."))
                }
            }
            items(shown.items) { item ->
                WithProblem(problem, item.id) {
                    ItemCard(item, shown.sources, enabled = item.id !in busy, onEdit = { editing = item }, onRemove = { removing = item })
                }
            }
            item(key = "add") {
                ConduitAccentButton(tr("Add a login, card or address"), { adding = true }, style = AccentButtonStyle.TONAL, icon = Icons.Rounded.Add)
            }
            if (shown.managers.isNotEmpty()) {
                item(key = "managers") {
                    ConduitSectionHeader(tr("Password managers"), horizontalPadding = 0.dp)
                    Note(tr("Hermes picks up a password manager installed on its computer. It asks you to unlock one the first time it needs a login from it; only the manager's session stays in Hermes' memory, never your master password."))
                }
            }
            items(shown.managers) { source ->
                val unchecked = lockUnchecked?.takeIf { error != null && it !in busy }
                    ?.let { it to trf("Conduit couldn't check that %s is locked. Pull down to check again.", source.displayName) }
                WithProblem(problem ?: unchecked, source.name) {
                    ManagerCard(
                        source,
                        checked = busy[source.name] ?: source.enabled,
                        enabled = source.name !in busy,
                        onEnabled = { on -> run(source.name, switchingTo = on, change = { vault.setEnabled(source.name, on) }) },
                        onUnlock = { unlocking = source },
                        onLock = {
                            run(source.name, change = { vault.lock(source.name).also { lockUnchecked = source.name } }) {
                                // One signed in with a token has no session to forget.
                                trf("Hermes still has %s unlocked. It may be signed in with a token, which Lock doesn't remove.", source.displayName)
                                    .takeIf { snapshot.stillUnlocked(source.name) }
                            }
                        },
                    )
                }
            }
        }
    }

    if (adding) {
        VaultItemSheet(item = null, onDismiss = { adding = false }) { request ->
            try {
                show(vault.add(request))
            } finally {
                // Also after a failure: Hermes may have saved it and its answer got lost.
                readAgain()
            }
        }
    }
    editing?.let { item ->
        VaultItemSheet(item, onDismiss = { editing = null }) { request ->
            try {
                show(vault.edit(item, request))
                solved(item.id)
            } finally {
                // Also after a refusal: it may have changed or gone since it was listed.
                readAgain(item.id)
            }
        }
    }
    unlocking?.let { source ->
        VaultUnlockSheet(source, onDismiss = { unlocking = null }) { password ->
            try {
                show(vault.unlock(source.name, password))
                solved(source.name)
            } finally {
                readAgain(source.name)
            }
        }
    }
    removing?.let { item ->
        ConfirmationDialog(
            title = tr("Remove this item?"),
            message = trf("Hermes forgets “%s”. This can't be undone.", item.label),
            confirmLabel = tr("Remove"),
            onConfirm = {
                removing = null
                run(item.id, change = { vault.remove(item.id) })
            },
            onDismiss = { removing = null },
            isDestructive = true,
        )
    }
}

private fun VaultSnapshot?.stillUnlocked(name: String) = this?.sources.orEmpty().any { it.name == name && it.enabled && it.unlocked }

@Composable
private fun Note(text: String, modifier: Modifier = Modifier) =
    Text(text, modifier, color = ConduitColors.TextSecondary, style = MaterialTheme.typography.bodySmall)

@Composable
private fun ItemCard(item: VaultItem, sources: List<VaultSource>, enabled: Boolean, onEdit: () -> Unit, onRemove: () -> Unit) {
    ConduitSettingsCard(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().padding(start = 14.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(kindIcon(item.knownKind), contentDescription = null, tint = ConduitColors.Accent, modifier = Modifier.size(20.dp))
            Column(Modifier.weight(1f).padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        item.label, Modifier.weight(1f, fill = false), color = ConduitColors.TextPrimary,
                        style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    if (item.hasOtp) SettingsStatusPill(tr("2FA codes"), ConduitColors.TextSecondary)
                }
                Text(
                    itemDetails(item, sources), color = ConduitColors.TextSecondary,
                    style = MaterialTheme.typography.bodySmall, maxLines = 4, overflow = TextOverflow.Ellipsis,
                )
            }
            if (item.isEditable) RowAction(Icons.Rounded.Edit, trf("Edit %s", item.label), enabled && !item.awaitsList, onEdit)
            if (item.isLocal) RowAction(Icons.Rounded.Delete, trf("Remove %s", item.label), enabled, onRemove)
        }
    }
}

/** [content], and under it what went wrong with a change to [id]. */
@Composable
private fun WithProblem(problem: Pair<String, String>?, id: String, content: @Composable () -> Unit) =
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        content()
        problem?.takeIf { it.first == id }?.let { SettingsNoticeBanner(it.second, isError = true) }
    }

@Composable
private fun RowAction(icon: ImageVector, label: String, enabled: Boolean, onClick: () -> Unit) {
    IconButton(onClick, enabled = enabled) {
        Icon(icon, label, tint = ConduitColors.TextSecondary.copy(alpha = if (enabled) 1f else 0.45f), modifier = Modifier.size(20.dp))
    }
}

private fun kindIcon(kind: VaultKind?): ImageVector = when (kind) {
    VaultKind.Payment -> Icons.Rounded.CreditCard
    VaultKind.Address -> Icons.Rounded.Home
    else -> Icons.Rounded.Key
}

/** The kind, the login's identifier, the site and where it lives, named as Hermes names it. */
private fun itemDetails(item: VaultItem, sources: List<VaultSource>): String = listOfNotNull(
    item.knownKind?.title ?: item.kind,
    item.identifier,
    item.shownOrigin,
    if (item.isLocal) {
        item.createdAt?.let {
            trf("Added %s", DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).format(it.atZoneSameInstant(ZoneId.systemDefault())))
        }
    } else {
        sources.firstOrNull { it.name == item.source }?.displayName ?: item.source
    },
).joinToString(" · ")

@Composable
private fun ManagerCard(
    source: VaultSource,
    checked: Boolean,
    enabled: Boolean,
    onEnabled: (Boolean) -> Unit,
    onUnlock: () -> Unit,
    onLock: () -> Unit,
) {
    ConduitSettingsCard(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        source.displayName, Modifier.weight(1f, fill = false), color = ConduitColors.TextPrimary,
                        style = MaterialTheme.typography.titleSmall,
                    )
                    SettingsStatusPill(source.status, if (source.enabled && source.unlocked) ConduitColors.Success else ConduitColors.TextSecondary)
                }
                if (source.installed) {
                    Switch(checked, onEnabled, Modifier.semantics { contentDescription = source.displayName }, enabled = enabled)
                }
            }
            Note(source.caption)
            if (source.installed && source.enabled) {
                if (source.unlocked) {
                    ConduitAccentButton(tr("Lock"), onLock, style = AccentButtonStyle.TONAL, icon = Icons.Rounded.Lock, enabled = enabled)
                } else {
                    ConduitAccentButton(tr("Unlock"), onUnlock, style = AccentButtonStyle.TONAL, icon = Icons.Rounded.LockOpen, enabled = enabled)
                }
            }
        }
    }
}

/**
 * A sheet something secret is typed into. Its own window is kept out of screenshots and screen capture, as
 * Android can send a screenshot to Hermes; the page behind it isn't. It stays up while [submit] runs, closes
 * once that is done, and shows why when it fails.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SecretSheet(
    title: String,
    action: String,
    onDismiss: () -> Unit,
    canSubmit: Boolean = true,
    submit: suspend () -> Unit,
    content: @Composable (working: Boolean, submit: () -> Unit) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var working by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var autofill by remember { mutableStateOf<AutofillManager?>(null) }

    // Before the fields go: Compose tells the phone's autofill a login was entered as they leave, and the phone
    // would offer to save it.
    fun close() {
        autofill?.cancel()
        onDismiss()
    }

    ModalBottomSheet(
        onDismissRequest = { if (!working) close() },
        sheetState = rememberModalBottomSheetState(
            skipPartiallyExpanded = true,
            confirmValueChange = { it != SheetValue.Hidden || !working },
        ),
        containerColor = ConduitColors.Background,
        properties = ModalBottomSheetProperties(securePolicy = SecureFlagPolicy.SecureOn),
    ) {
        // The sheet has its own window, so its own autofill.
        val manager = LocalAutofillManager.current
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        DisposableEffect(manager, lifecycle) {
            autofill = manager
            // Turning or folding the phone takes the sheet down with the activity.
            val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_DESTROY) manager?.cancel() }
            lifecycle.addObserver(observer)
            onDispose { lifecycle.removeObserver(observer) }
        }

        fun send() {
            if (working || !canSubmit) return
            working = true
            error = null
            scope.launch {
                try {
                    submit()
                    close()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    error = dashboardErrorMessage(e)
                } finally {
                    working = false
                }
            }
        }

        ConduitSheetHeader(title, onDismiss = { if (!working) close() })
        Column(
            Modifier
                .weight(1f, fill = false)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = ConduitSpacing.ScreenHorizontal, vertical = 12.dp)
                .navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            content(working, ::send)
            error?.let { SettingsNoticeBanner(it, isError = true) }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ConduitAccentButton(action, ::send, enabled = canSubmit && !working)
                if (working) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = ConduitColors.Accent)
            }
        }
    }
    // Whatever else takes the sheet away, like another profile. After the sheet, so it runs before the fields go.
    DisposableEffect(Unit) { onDispose { autofill?.cancel() } }
}

/** Unlocks a password manager for Hermes with its master password (iOS `VaultSourceUnlockSheet`). */
@Composable
private fun VaultUnlockSheet(source: VaultSource, onDismiss: () -> Unit, unlock: suspend (String) -> Unit) {
    var password by remember { mutableStateOf("") }
    SecretSheet(
        trf("Unlock %s", source.displayName), tr("Unlock"), onDismiss,
        canSubmit = password.isNotEmpty(), submit = { unlock(password) },
    ) { working, submit ->
        Note(trf("Hermes hands your master password to %s on its computer and forgets it. It's never saved, logged or shown to the model.", source.displayName))
        PromptField(
            password, { password = it }, "", !working, KeyboardType.Password, ImeAction.Send,
            masked = true, label = tr("Master password"), onAction = submit,
        )
    }
}

/**
 * Adds a login, card or address to Hermes' own vault, or edits [item] (iOS `VaultItemSheet`). An edit opens
 * on what Hermes describes; a secret field left blank keeps the saved one.
 */
@Composable
private fun VaultItemSheet(item: VaultItem?, onDismiss: () -> Unit, save: suspend (VaultItemRequest) -> Unit) {
    var draft by remember { mutableStateOf(item?.let(VaultItemDraft::editing) ?: VaultItemDraft()) }
    SecretSheet(
        title = item?.let { trf("Edit %s", it.label) } ?: tr("Add to vault"),
        action = tr("Save"),
        onDismiss = onDismiss,
        submit = { save(draft.request(editing = item != null)) },
    ) { working, _ ->
        val focus = LocalFocusManager.current

        @Composable
        fun Field(
            label: String,
            value: String,
            keyboard: KeyboardType = KeyboardType.Text,
            secret: Boolean = false,
            autofill: ContentType? = null,
            onChange: (String) -> Unit,
        ) = PromptField(
            value, onChange, "", !working, keyboard, ImeAction.Next,
            masked = secret, label = label, autofillContentType = autofill, onAction = { focus.moveFocus(FocusDirection.Down) },
        )

        if (item == null) {
            val autofill = LocalAutofillManager.current
            SettingsSegmentedBar(
                VaultKind.entries, draft.kind, { it.title },
                {
                    // The login's fields leave, as in SecretSheet's close.
                    autofill?.cancel()
                    draft = draft.copy(kind = it)
                },
                enabled = !working,
            )
        }
        ConduitSectionHeader(tr("Name and site"), horizontalPadding = 0.dp)
        Field(tr("Label, like GitHub work account"), draft.label) { draft = draft.copy(label = it) }
        Field(
            if (draft.kind == VaultKind.Login) tr("Site, like github.com") else tr("Site (optional)"),
            draft.origin, KeyboardType.Uri,
        ) { draft = draft.copy(origin = it) }
        if (item != null) Note(tr("Hermes never sends back what it keeps secret, so those fields are empty. Leave one blank to keep what is saved."))

        ConduitSectionHeader(draft.kind.title, horizontalPadding = 0.dp)
        when (draft.kind) {
            VaultKind.Login -> {
                SettingsSegmentedBar(
                    VaultItemDraft.IdentifierType.entries, draft.identifierType, { it.title },
                    { draft = draft.copy(identifierType = it) }, enabled = !working,
                )
                val keyboard = when (draft.identifierType) {
                    VaultItemDraft.IdentifierType.Email -> KeyboardType.Email
                    VaultItemDraft.IdentifierType.Phone -> KeyboardType.Phone
                    VaultItemDraft.IdentifierType.Username -> KeyboardType.Ascii
                }
                Field(draft.identifierType.title, draft.identifier, keyboard, autofill = LoginIdentifierContentType) { draft = draft.copy(identifier = it) }
                Field(tr("Password"), draft.password, KeyboardType.Password, secret = true, autofill = ContentType.Password) { draft = draft.copy(password = it) }
                Field(tr("Authenticator key (optional)"), draft.otpSecret, KeyboardType.Password, secret = true) { draft = draft.copy(otpSecret = it) }
                Note(tr("The setup key a site shows when you turn on two-factor sign-in, or its otpauth:// link. With it saved, Hermes makes the codes itself."))
            }
            VaultKind.Payment -> {
                Field(tr("Card number"), draft.cardNumber, KeyboardType.NumberPassword, secret = true) { draft = draft.copy(cardNumber = it) }
                Field(tr("Name on card (optional)"), draft.cardholderName) { draft = draft.copy(cardholderName = it) }
                Field(tr("Month"), draft.expMonth, KeyboardType.Number) { draft = draft.copy(expMonth = it) }
                Field(tr("Year"), draft.expYear, KeyboardType.Number) { draft = draft.copy(expYear = it) }
                Field(tr("Security code"), draft.cvc, KeyboardType.NumberPassword, secret = true) { draft = draft.copy(cvc = it) }
                Field(tr("Billing postal code (optional)"), draft.postalCode) { draft = draft.copy(postalCode = it) }
            }
            VaultKind.Address -> {
                Field(tr("Street"), draft.addressLine1) { draft = draft.copy(addressLine1 = it) }
                Field(tr("Apartment, suite (optional)"), draft.addressLine2) { draft = draft.copy(addressLine2 = it) }
                Field(tr("City"), draft.city) { draft = draft.copy(city = it) }
                Field(tr("State or region (optional)"), draft.state) { draft = draft.copy(state = it) }
                Field(tr("Postal code"), draft.postalCode) { draft = draft.copy(postalCode = it) }
                Field(tr("Country"), draft.country) { draft = draft.copy(country = it) }
            }
        }
        // Under the secret fields: the label, site and login name above do show in the list.
        Note(tr("Saved encrypted on the Hermes computer. Conduit keeps none of it and never shows it again."))
    }
}
