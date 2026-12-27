package app.conduit.android.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import app.conduit.android.data.tr
import app.conduit.android.ui.theme.AppearanceSettings
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitHairlineDivider
import app.conduit.android.ui.theme.ConduitSettingsCard
import app.conduit.android.ui.theme.ConduitSpacing
import app.conduit.android.ui.theme.V2Tab
import app.conduit.android.ui.theme.withPlacesMoved

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ReorderPlacesSheet(shown: List<V2Tab>, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val view = LocalView.current
    val order = AppearanceSettings.placeOrder
    val scroll = rememberScrollState()
    val viewport = remember(scroll) { ReorderViewport(scroll) }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = ConduitColors.Background,
    ) {
        Column(
            Modifier.fillMaxWidth().navigationBarsPadding().then(viewport.modifier()).verticalScroll(scroll)
                .padding(horizontal = ConduitSpacing.ScreenHorizontal).padding(bottom = ConduitSpacing.XL),
        ) {
            Text(
                tr("Reorder"),
                color = ConduitColors.TextPrimary,
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(vertical = ConduitSpacing.SM).semantics { heading() },
            )
            ConduitSettingsCard {
                ReorderList(
                    keys = shown.map { it.token },
                    viewport = viewport,
                    onMoved = { AppearanceSettings.setPlaceOrder(context, order.withPlacesMoved(it)) },
                ) { token, index, handle ->
                    val tab = V2Tab.fromToken(token) ?: return@ReorderList
                    if (index > 0) ConduitHairlineDivider()
                    ReorderRow(tab.title, handle, mark = {
                        Icon(tab.icon, null, Modifier.size(ConduitSpacing.XL), tint = ConduitColors.Accent)
                    })
                }
            }
            if (order != V2Tab.optional) {
                TextButton(
                    onClick = {
                        Haptics.selection(view)
                        AppearanceSettings.setPlaceOrder(context, V2Tab.optional)
                    },
                    modifier = Modifier.padding(vertical = ConduitSpacing.SM),
                ) { Text(tr("Reset to automatic order"), color = ConduitColors.Accent) }
            }
        }
    }
}
