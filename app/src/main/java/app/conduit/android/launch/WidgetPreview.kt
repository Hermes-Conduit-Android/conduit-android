package app.conduit.android.launch

import android.widget.FrameLayout
import android.widget.RemoteViews
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import app.conduit.android.data.tr

/** The launcher widget's height for a preview size; its compact layout starts below 110 dp. */
internal fun PreviewSize.launcherHeightDp() = when (this) {
    PreviewSize.COMPACT -> 56
    PreviewSize.STANDARD -> 110
    PreviewSize.EXPANDED -> 160
}

/**
 * The widget as the home screen would draw it: the same RemoteViews, inflated
 * at [size] in dp on a stand-in wallpaper, scaled down only if the screen is
 * narrower. It is a simulation; a launcher may crop, round or recolour it.
 */
@Composable
internal fun WidgetPreview(size: PreviewSize, heightDp: Int, build: (widthDp: Int, heightDp: Int) -> RemoteViews) {
    val context = LocalContext.current
    val remote = remember(build, size, heightDp) { build(size.widthDp, heightDp) }
    val description = tr("Simulated widget preview")
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val scale = minOf(1f, (maxWidth - 24.dp).value / size.widthDp)
        Box(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(18.dp))
                .background(Brush.linearGradient(listOf(Color(0xFF34476F), Color(0xFF7B4B73), Color(0xFFD98A5B))))
                .padding(12.dp)
                .semantics { contentDescription = description },
            contentAlignment = Alignment.Center,
        ) {
            Box(Modifier.size((size.widthDp * scale).dp, (heightDp * scale).dp)) {
                AndroidView(
                    factory = { FrameLayout(it).apply { importantForAccessibility = FrameLayout.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS } },
                    update = { frame ->
                        frame.removeAllViews()
                        frame.addView(remote.apply(context, frame))
                    },
                    modifier = Modifier
                        .requiredSize(size.widthDp.dp, heightDp.dp)
                        .graphicsLayer {
                            // requiredSize centres the full-size view in the scaled box, so scale about its centre.
                            scaleX = scale
                            scaleY = scale
                        },
                )
            }
        }
    }
}
