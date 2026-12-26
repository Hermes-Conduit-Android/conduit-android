package app.conduit.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Backup
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.CreditCard
import androidx.compose.material.icons.rounded.DirectionsCar
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.Flight
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.ForkRight
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.LocalShipping
import androidx.compose.material.icons.rounded.Mail
import androidx.compose.material.icons.rounded.Newspaper
import androidx.compose.material.icons.rounded.Sensors
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.ShoppingCart
import androidx.compose.material.icons.rounded.ShowChart
import androidx.compose.material.icons.rounded.WbSunny
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.conduit.android.data.FeedIcon
import app.conduit.android.data.FeedIcons
import app.conduit.android.data.FeedLook
import app.conduit.android.data.FeedLooks
import app.conduit.android.data.FeedRow
import app.conduit.android.ui.theme.ClampedFontScale
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitSourceCircle

@Composable
internal fun rememberFeedLooks(rows: List<FeedRow>): FeedLooks {
    val chosen by FeedIcons.chosen.collectAsStateWithLifecycle()
    return remember(rows, chosen) { FeedLooks(rows, chosen) }
}

/** A feed's icon or first letter in its own colour. The feed's name is always beside it, so it says nothing itself. */
@Composable
internal fun FeedMarkCircle(look: FeedLook, modifier: Modifier = Modifier, muted: Boolean = false, size: Dp = 38.dp) {
    val tint = if (muted) ConduitColors.TextSecondary else ConduitColors.feed(look.shade)
    val icon = look.icon.image
    if (icon != null) {
        ConduitSourceCircle(icon, tint, modifier, size = size, iconSize = size / 2)
        return
    }
    Box(
        modifier.size(size).clip(CircleShape).background(tint.copy(alpha = 0.14f)).border(0.5.dp, tint.copy(alpha = 0.25f), CircleShape)
            .clearAndSetSemantics {},
        contentAlignment = Alignment.Center,
    ) {
        ClampedFontScale(1f) {
            Text(look.letter, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = tint, maxLines = 1)
        }
    }
}

internal fun folderIcon(name: String): ImageVector =
    FeedIcon.suggested(name, "").image ?: Icons.Rounded.Folder

/** Null for the letter. */
private val FeedIcon.image: ImageVector?
    get() = when (this) {
        FeedIcon.LETTER -> null
        FeedIcon.MONEY -> Icons.Rounded.CreditCard
        FeedIcon.CODE -> Icons.Rounded.ForkRight
        FeedIcon.HOME -> Icons.Rounded.Home
        FeedIcon.SERVER -> Icons.Rounded.Dns
        FeedIcon.BACKUP -> Icons.Rounded.Backup
        FeedIcon.SECURITY -> Icons.Rounded.Shield
        FeedIcon.DELIVERY -> Icons.Rounded.LocalShipping
        FeedIcon.CALENDAR -> Icons.Rounded.CalendarMonth
        FeedIcon.MAIL -> Icons.Rounded.Mail
        FeedIcon.NEWS -> Icons.Rounded.Newspaper
        FeedIcon.CHART -> Icons.Rounded.ShowChart
        FeedIcon.HEALTH -> Icons.Rounded.Favorite
        FeedIcon.WEATHER -> Icons.Rounded.WbSunny
        FeedIcon.CAR -> Icons.Rounded.DirectionsCar
        FeedIcon.SHOPPING -> Icons.Rounded.ShoppingCart
        FeedIcon.SENSOR -> Icons.Rounded.Sensors
        FeedIcon.TRAVEL -> Icons.Rounded.Flight
    }
