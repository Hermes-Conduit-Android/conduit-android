package app.conduit.android.ui.cards

import app.conduit.android.data.tr
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.ContactsContract
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.conduit.android.phone.PhonePerson
import app.conduit.android.phone.PhoneSyncHooks
import app.conduit.android.proto.CardPerson
import app.conduit.android.proto.ContactCard
import app.conduit.android.ui.ConduitIcons
import app.conduit.android.ui.theme.ConduitColors
import coil3.compose.AsyncImage

/**
 * What Hermes has on someone (`RichContactCard`, `RichMediaCardViews.swift:447-635`).
 *
 * Matches each person against the user's shared picked people (when Contacts sharing is on)
 * to show "In your contacts", and offers "Add to Contacts" via the system's new-contact intent.
 */
@Composable
fun ContactCardView(card: ContactCard) {
    val flow = remember { PhoneSyncHooks.pickedPeopleState?.invoke() }
    val phoneState = flow?.collectAsState()?.value
    val shared = if (phoneState?.preferences?.contacts == true) phoneState.people else emptyList()
    CardFrame(title = card.title, source = card.source) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            card.people.forEachIndexed { index, person ->
                if (index > 0) HorizontalDivider(color = ConduitColors.SurfaceVariant)
                val known = PhonePerson.match(shared, person.name, person.dialable, person.email)
                PersonRow(person, known)
            }
        }
    }
}

@Composable
private fun PersonRow(person: CardPerson, known: PhonePerson? = null) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Avatar(person)
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = person.name,
                    color = ConduitColors.TextPrimary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                person.detail?.let {
                    Text(text = it, color = ConduitColors.TextSecondary, fontSize = 12.sp)
                }
                if (known != null) {
                    val relation = known.relation?.takeIf { it.isNotBlank() }
                    val badge = if (relation != null) "${tr("In your contacts")} · $relation" else tr("In your contacts")
                    Text(
                        text = badge,
                        color = ConduitColors.Accent,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
        person.phone?.let { Text(text = it, color = ConduitColors.TextSecondary, fontSize = 12.sp) }
        person.email?.let { Text(text = it, color = ConduitColors.TextSecondary, fontSize = 12.sp) }
        person.address?.let { Text(text = it, color = ConduitColors.TextSecondary, fontSize = 12.sp) }
        person.note?.let {
            Text(
                text = it,
                color = ConduitColors.TextPrimary,
                fontSize = 12.sp,
                fontStyle = FontStyle.Italic,
            )
        }
        person.message?.let {
            Text(
                text = it,
                color = ConduitColors.TextPrimary,
                fontSize = 15.sp,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(ConduitColors.Accent.copy(alpha = 0.10f))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            )
        }
        PersonActions(person)
    }
}

/** Their initials, and their photo over them when Hermes found one (iOS `RichPersonRow.avatar`). */
@Composable
private fun Avatar(person: CardPerson) {
    Box(
        modifier = Modifier.size(46.dp).clip(CircleShape).background(ConduitColors.Accent.copy(alpha = 0.16f)),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = initials(person.name),
            color = ConduitColors.Accent,
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
        )
        person.photo?.let {
            AsyncImage(
                model = it.url,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

/** "Send text", "Call", "Message", "Email", "Website" and "Add to Contacts" (iOS `RichPersonRow.actions`). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PersonActions(person: CardPerson) {
    val context = LocalContext.current
    val message = person.message
    val dialable = person.dialable
    val reachable = person.phone != null || person.email != null
    if (!reachable && person.url == null) return
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // Messages sends a text to a number or, over iMessage, an email;
        // Android's messaging app needs a number.
        if (message != null && dialable != null) {
            ActionChip(title = tr("Send text"), icon = ConduitIcons.Paperplane, prominent = true) {
                sendText(context, dialable, message)
            }
        }
        dialable?.let { number ->
            ActionChip(title = tr("Call"), icon = ConduitIcons.Phone) {
                launch(context, Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", number, null)))
            }
            // A person with a text to send has Send text in Message's place.
            if (message == null) {
                ActionChip(title = tr("Message"), icon = ConduitIcons.Chat) {
                    launch(context, Intent(Intent.ACTION_SENDTO, Uri.fromParts("sms", number, null)))
                }
            }
        }
        person.email?.let { email ->
            ActionChip(title = tr("Email"), icon = ConduitIcons.Envelope) {
                launch(context, Intent(Intent.ACTION_SENDTO, Uri.fromParts("mailto", email, null)))
            }
        }
        person.url?.let { url ->
            ActionChip(title = tr("Website"), icon = ConduitIcons.Globe) { openUrl(context, url) }
        }
        if (reachable) {
            ActionChip(title = tr("Add to Contacts"), icon = ConduitIcons.PersonAdd) {
                addToContacts(context, person)
            }
        }
    }
}

@Composable
private fun ActionChip(
    title: String,
    icon: ImageVector,
    prominent: Boolean = false,
    onClick: () -> Unit,
) {
    val content = if (prominent) ConduitColors.Background else ConduitColors.Accent
    Row(
        modifier = Modifier
            .clip(CircleShape)
            .background(if (prominent) ConduitColors.Accent else ConduitColors.Accent.copy(alpha = 0.14f))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(12.dp), tint = content)
        Spacer(Modifier.width(4.dp))
        Text(text = tr(title), color = content, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
    }
}

/**
 * The system's Messages composer, filled in with Hermes' text; only the
 * user's tap there sends it (`RichTextComposeSheet`, `RichMediaCardViews.swift:664-700`).
 */
private fun sendText(context: Context, recipient: String, message: String) {
    val intent = Intent(Intent.ACTION_SENDTO, Uri.fromParts("smsto", recipient, null))
    intent.putExtra("sms_body", message)
    launch(context, intent)
}

/**
 * The system's new-contact screen, filled in from the card. It runs outside
 * Conduit's process, so it needs no contacts permission (iOS
 * `RichNewContactSheet`, RichMediaCardViews.swift:704-744).
 */
private fun addToContacts(context: Context, person: CardPerson) {
    val intent = Intent(Intent.ACTION_INSERT).apply {
        type = ContactsContract.RawContacts.CONTENT_TYPE
        putExtra(ContactsContract.Intents.Insert.NAME, person.name)
        person.detail?.let { putExtra(ContactsContract.Intents.Insert.JOB_TITLE, it) }
        person.phone?.let { putExtra(ContactsContract.Intents.Insert.PHONE, it) }
        person.email?.let { putExtra(ContactsContract.Intents.Insert.EMAIL, it) }
    }
    launch(context, intent)
}

private fun initials(name: String): String =
    name.split(" ").filter { it.isNotEmpty() }.take(2).map { it.first() }.joinToString("").uppercase()
