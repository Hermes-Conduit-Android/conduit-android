package app.conduit.android.ui

import app.conduit.android.data.tr
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitDropdownMenu

/**
 * iOS `ConduitMenuPicker`: a labelled row, its current choice on the right
 * and a chevron, opening the choices as a menu. Used by the scheduled-job
 * editor's Advanced card (run mode, change monitor) and a blueprint's form.
 */
@Composable
internal fun <T> CronPickerRow(
    label: String,
    selected: T,
    options: List<Pair<T, String>>,
    enabled: Boolean,
    onSelect: (T) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    val current = options.firstOrNull { it.first == selected }?.second
        ?: options.firstOrNull()?.second.orEmpty()
    val shape = RoundedCornerShape(14.dp)
    Box {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clip(shape)
                .background(ConduitColors.overlay(0.06f))
                .border(0.5.dp, ConduitColors.overlay(0.08f), shape)
                .clickable(enabled = enabled && options.isNotEmpty(), role = Role.Button) { open = true }
                .padding(horizontal = 12.dp, vertical = 12.dp),
        ) {
            Text(tr(label), color = ConduitColors.TextSecondary, fontSize = 15.sp)
            Spacer(Modifier.width(12.dp))
            Text(
                text = current,
                color = ConduitColors.TextPrimary,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
                textAlign = TextAlign.End,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            Icon(
                ConduitIcons.ChevronDown,
                contentDescription = null,
                tint = ConduitColors.TextSecondary,
                modifier = Modifier.size(14.dp),
            )
        }
        ConduitDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEach { (value, title) ->
                DropdownMenuItem(
                    text = { Text(title, color = ConduitColors.TextPrimary) },
                    modifier = Modifier.semantics { this.selected = value == selected },
                    onClick = {
                        open = false
                        onSelect(value)
                    },
                )
            }
        }
    }
}

/** A row that opens another page, as iOS `SettingsLinkRow`: a name, its value and a chevron. */
@Composable
internal fun CronLinkRow(
    label: String,
    value: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(vertical = 4.dp),
    ) {
        Text(tr(label), color = ConduitColors.TextPrimary, fontSize = 15.sp)
        Text(
            text = value,
            color = ConduitColors.TextSecondary,
            fontSize = 15.sp,
            textAlign = TextAlign.End,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Icon(
            ConduitIcons.ChevronRight,
            contentDescription = null,
            tint = ConduitColors.TextSecondary,
            modifier = Modifier.size(14.dp),
        )
    }
}
