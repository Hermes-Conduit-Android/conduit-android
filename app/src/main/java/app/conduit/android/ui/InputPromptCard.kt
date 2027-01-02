package app.conduit.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuKeys
import androidx.compose.foundation.text.contextmenu.modifier.filterTextContextMenuComponents
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Pin
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.VpnKey
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentDataType
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalAutofillManager
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.semantics.contentDataType
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.cutText
import androidx.compose.ui.semantics.isSensitiveData
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.conduit.android.data.tr
import app.conduit.android.proto.InputPromptActivity
import app.conduit.android.proto.InputPromptKind
import app.conduit.android.proto.InputPromptStatus
import app.conduit.android.ui.theme.AccentButtonStyle
import app.conduit.android.ui.theme.ConduitAccentButton
import app.conduit.android.ui.theme.ConduitChatCard
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitRadius

/**
 * Private-input prompt card (`sudo`, `secret`, `vault.*`), ported from iOS `InputPromptCard`.
 * Typed values stay strictly in local Compose state and clear on settle, skip, or expiry.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun InputPromptCard(
    prompt: InputPromptActivity,
    onSubmit: (String) -> Unit,
    onSkip: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var value by remember(prompt.requestId) { mutableStateOf("") }
    var identifier by remember(prompt.requestId) { mutableStateOf("") }
    val passwordFocus = remember(prompt.requestId) { FocusRequester() }
    val autofillManager = LocalAutofillManager.current
    val isAutofillPrompt = prompt.kind == InputPromptKind.VaultSaveLogin || prompt.kind == InputPromptKind.VaultCode

    // Wipe typed secrets once terminal; keep on Error so the user can retry.
    LaunchedEffect(prompt.status) {
        if (!prompt.isAnswerable && prompt.status != InputPromptStatus.Submitting) {
            val hadInput = value.isNotEmpty() || identifier.isNotEmpty()
            value = ""
            identifier = ""
            if (isAutofillPrompt && hadInput) autofillManager?.cancel()
        }
    }
    DisposableEffect(prompt.requestId) {
        onDispose {
            if (isAutofillPrompt && (value.isNotEmpty() || identifier.isNotEmpty())) autofillManager?.cancel()
        }
    }

    val (statusTitle, statusColor) = statusPresentation(prompt.status)
    val ui = kindUi(prompt)
    val computedAnswer = inputPromptAnswer(prompt.kind, identifier, value)
    val canAnswer = prompt.isAnswerable

    fun submit() {
        val answer = computedAnswer ?: return
        if (!canAnswer) return
        if (isAutofillPrompt) autofillManager?.cancel()
        onSubmit(answer)
    }

    fun skip() {
        if (!canAnswer) return
        value = ""
        identifier = ""
        if (isAutofillPrompt) autofillManager?.cancel()
        onSkip()
    }

    ConduitChatCard(
        modifier = modifier.fillMaxWidth().padding(vertical = 4.dp),
        cornerRadius = ConduitRadius.ChatCard,
        tint = statusColor.copy(alpha = 0.08f),
    ) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(ui.icon, contentDescription = null, tint = statusColor, modifier = Modifier.size(16.dp))
                    Text(statusTitle, color = statusColor, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.5.sp)
                    when (prompt.status) {
                        InputPromptStatus.Submitting ->
                            CircularProgressIndicator(Modifier.size(12.dp), strokeWidth = 1.5.dp, color = ConduitColors.Attention)
                        InputPromptStatus.Expired ->
                            Icon(Icons.Rounded.Schedule, contentDescription = null, tint = ConduitColors.TextSecondary, modifier = Modifier.size(14.dp))
                        else -> Unit
                    }
                }
                Text(prompt.title, color = ConduitColors.TextPrimary, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold))
            }

            ui.note?.let { Text(it, color = ConduitColors.TextSecondary, style = MaterialTheme.typography.bodySmall) }

            if (ui.detail.isNotEmpty()) {
                SelectionContainer {
                    Box(
                        Modifier.fillMaxWidth().heightIn(max = 120.dp)
                            .background(ConduitColors.TextPrimary.copy(alpha = 0.06f), RoundedCornerShape(14.dp))
                            .verticalScroll(rememberScrollState()).padding(12.dp),
                    ) {
                        Text(ui.detail, color = ConduitColors.TextPrimary, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }

            val bodyMedium = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium)
            when (prompt.status) {
                InputPromptStatus.Submitted -> StatusRow(Icons.Rounded.Check, tr("Sent"), ConduitColors.Success, bodyMedium)
                InputPromptStatus.Skipped -> StatusRow(Icons.Rounded.SkipNext, tr("Skipped"), ConduitColors.TextSecondary, bodyMedium)
                InputPromptStatus.Expired -> Text(
                    prompt.error?.ifEmpty { null } ?: tr("This request is no longer active."),
                    color = ConduitColors.TextSecondary,
                    style = MaterialTheme.typography.bodySmall,
                )
                InputPromptStatus.Pending, InputPromptStatus.Submitting, InputPromptStatus.Error -> {
                    val isLogin = prompt.kind == InputPromptKind.VaultSaveLogin
                    val isCode = prompt.kind == InputPromptKind.VaultCode
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (isLogin) {
                            PromptField(
                                identifier, { identifier = it }, tr("Email or username"), canAnswer,
                                KeyboardType.Email, ImeAction.Next, autofillContentType = LoginIdentifierContentType,
                                onAction = { passwordFocus.requestFocus() },
                            )
                        }
                        PromptField(
                            value, { value = it }, ui.placeholder, canAnswer,
                            if (isCode) KeyboardType.Ascii else KeyboardType.Password, ImeAction.Send,
                            masked = !isCode,
                            resetKey = prompt.requestId,
                            autofillContentType = if (isLogin) ContentType.Password else if (isCode) ContentType.SmsOtpCode else null,
                            modifier = if (isLogin) Modifier.focusRequester(passwordFocus) else Modifier,
                            onAction = ::submit,
                        )
                    }
                    FlowRow(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        itemVerticalAlignment = Alignment.CenterVertically,
                    ) {
                        ConduitAccentButton(ui.send, ::submit, icon = Icons.AutoMirrored.Rounded.Send, enabled = canAnswer && computedAnswer != null)
                        ConduitAccentButton(ui.skip, ::skip, style = AccentButtonStyle.TONAL, enabled = canAnswer)
                    }
                }
            }

            if (prompt.status == InputPromptStatus.Error && !prompt.error.isNullOrEmpty()) {
                StatusRow(Icons.Rounded.ErrorOutline, prompt.error, ConduitColors.Destructive, MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
internal fun StatusRow(icon: ImageVector, label: String, color: Color, style: TextStyle) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Icon(icon, contentDescription = null, tint = color, modifier = Modifier.size(16.dp))
        Text(label, color = color, style = style)
    }
}

@Composable
internal fun PromptField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    enabled: Boolean,
    keyboardType: KeyboardType,
    imeAction: ImeAction,
    masked: Boolean = false,
    resetKey: String = "",
    label: String? = null,
    autofillContentType: ContentType? = null,
    modifier: Modifier = Modifier,
    onAction: () -> Unit = {},
) {
    // Re-mask whenever the prompt changes or disables (e.g. while Submitting).
    var revealed by remember(resetKey, enabled) { mutableStateOf(false) }
    // Tag vault login/OTP fields and opt other prompts out; submitting/dismissing cancels autofill.
    val hidden = masked && !revealed
    val clipboard = LocalClipboard.current
    val pasteOnly = remember(clipboard) { PasteOnly(clipboard) }
    CompositionLocalProvider(LocalClipboard provides if (hidden) pasteOnly else clipboard) {
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            enabled = enabled,
            singleLine = true,
            label = label?.let { { Text(it) } },
            placeholder = { Text(placeholder) },
            visualTransformation = when {
                !hidden -> VisualTransformation.None
                autofillContentType == null -> UntaggedMask
                else -> PasswordVisualTransformation()
            },
            trailingIcon = if (!masked) null else {
                {
                    IconButton(onClick = { revealed = !revealed }, enabled = enabled) {
                        Icon(
                            if (revealed) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                            if (revealed) tr("Hide password") else tr("Show password"),
                            tint = ConduitColors.TextSecondary.copy(alpha = if (enabled) 1f else 0.45f),
                        )
                    }
                }
            },
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.None,
                autoCorrectEnabled = false,
                keyboardType = keyboardType,
                imeAction = imeAction,
            ),
            keyboardActions = KeyboardActions(onNext = { onAction() }, onSend = { onAction() }),
            shape = RoundedCornerShape(14.dp),
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = ConduitColors.Surface,
                unfocusedContainerColor = ConduitColors.Surface,
                disabledContainerColor = ConduitColors.Surface.copy(alpha = 0.6f),
                disabledTextColor = ConduitColors.TextSecondary,
                unfocusedBorderColor = ConduitColors.CardStroke,
            ),
            modifier = modifier
                .then(autofillContentType?.let { Modifier.semantics { contentType = it } } ?: Modifier.noAutofill())
                .then(if (!masked) Modifier else Modifier.semantics {
                    isSensitiveData = true
                    if (autofillContentType == null) contentType = NotForAutofill
                    // Compose would delete what it cuts, with nothing copied.
                    if (hidden) cutText { true }
                })
                .onPreviewKeyEvent { hidden && it.isCut }
                .filterTextContextMenuComponents { !hidden || (it.key != TextContextMenuKeys.CopyKey && it.key != TextContextMenuKeys.CutKey) }
                .fillMaxWidth(),
        )
    }
}

/**
 * For a secret that isn't a login's password. Compose tells the phone's autofill that a field with a password
 * keyboard, or drawn by [PasswordVisualTransformation] itself, is one, even with [noAutofill]. So it gets
 * Android's hint for a field autofill has no part in (`HintConstants.AUTOFILL_HINT_NOT_APPLICABLE`), and the
 * same dots under another name.
 */
internal val NotForAutofill = ContentType("notApplicable")
private object UntaggedMask : VisualTransformation by PasswordVisualTransformation()

private val KeyEvent.isCut: Boolean
    get() = key == Key.Cut || (key == Key.X && isCtrlPressed)

/** Under a hidden secret, which can be pasted into but not copied: Compose only stops that for [PasswordVisualTransformation] itself. */
private class PasteOnly(private val clipboard: Clipboard) : Clipboard by clipboard {
    override suspend fun setClipEntry(clipEntry: ClipEntry?) = Unit
}

/** Computes the wire answer for [kind], or null when nothing valid is entered yet. */
internal fun inputPromptAnswer(kind: InputPromptKind, identifier: String, value: String): String? = when (kind) {
    InputPromptKind.VaultSaveLogin -> InputPromptActivity.loginAnswer(identifier, value)
    InputPromptKind.VaultCode -> InputPromptActivity.codeAnswer(value).takeIf { it.isNotEmpty() }
    // Sent untrimmed so passwords with spaces survive; all-whitespace is rejected.
    InputPromptKind.Sudo, InputPromptKind.Secret, InputPromptKind.VaultUnlock -> value.takeIf { it.isNotBlank() }
}

private fun statusPresentation(status: InputPromptStatus): Pair<String, Color> = when (status) {
    InputPromptStatus.Pending -> tr("INPUT NEEDED") to ConduitColors.Attention
    InputPromptStatus.Submitting -> tr("SENDING") to ConduitColors.Attention
    InputPromptStatus.Submitted -> tr("SENT") to ConduitColors.Success
    InputPromptStatus.Skipped -> tr("SKIPPED") to ConduitColors.TextSecondary
    InputPromptStatus.Expired -> tr("EXPIRED") to ConduitColors.Destructive
    InputPromptStatus.Error -> tr("TRY AGAIN") to ConduitColors.Destructive
}

private data class KindUi(
    val icon: ImageVector,
    val placeholder: String,
    val detail: String = "",
    val send: String = tr("Send"),
    val skip: String = tr("Skip"),
    val note: String? = null,
)

private fun kindUi(p: InputPromptActivity): KindUi = when (p.kind) {
    InputPromptKind.Sudo -> KindUi(Icons.Rounded.Shield, tr("sudo password"), p.command)
    InputPromptKind.Secret -> KindUi(Icons.Rounded.Key, tr("Secret value"), p.envVar)
    InputPromptKind.VaultUnlock -> KindUi(Icons.Rounded.Lock, tr("Master password"))
    InputPromptKind.VaultSaveLogin -> KindUi(
        Icons.Rounded.VpnKey, tr("Password"), p.origin, tr("Save & sign in"), tr("Don't save"),
        tr("Hermes reached this sign-in page and has no login for it. It's saved encrypted where Hermes runs and filled into the page; the model never sees the password."),
    )
    InputPromptKind.VaultCode -> KindUi(
        Icons.Rounded.Pin, tr("Verification code"), send = tr("Enter code"),
        note = tr("The site is asking for a one-time code from a text message, email or authenticator app. Hermes types it into the page; the model never sees it."),
    )
}

internal val LoginIdentifierContentType: ContentType = ContentType.Username + ContentType.EmailAddress

internal fun Modifier.noAutofill(): Modifier = semantics { contentDataType = ContentDataType.None }
