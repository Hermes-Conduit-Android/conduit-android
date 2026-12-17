package app.conduit.android.launch

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.view.View
import android.widget.FrameLayout
import android.widget.RemoteViews
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import kotlin.math.roundToInt

/**
 * Renders every theme at compact and expanded sizes to PNG contact sheets in
 * app/build/widget-gallery, which CI uploads. These are simulations: the real
 * RemoteViews inflated by Robolectric's native graphics onto a stand-in
 * wallpaper, with synthetic sample pictures. They are not launcher screenshots.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "xxhdpi", application = Application::class)
class WidgetGalleryTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val density get() = app.resources.displayMetrics.density
    private fun px(dp: Number) = (dp.toFloat() * density).roundToInt()

    /** A stand-in portrait: a coloured gradient with a head and shoulders, one hue per agent. */
    private fun sample(hue: Float): Bitmap {
        val size = 128
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.shader = LinearGradient(0f, 0f, size.toFloat(), size.toFloat(), android.graphics.Color.HSVToColor(floatArrayOf(hue, 0.6f, 0.9f)), android.graphics.Color.HSVToColor(floatArrayOf((hue + 40) % 360, 0.8f, 0.35f)), Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, size.toFloat(), size.toFloat(), paint)
        paint.shader = null
        paint.color = 0xCC101820.toInt()
        canvas.drawCircle(size / 2f, size * 0.38f, size * 0.17f, paint)
        canvas.drawOval(size * 0.2f, size * 0.6f, size * 0.8f, size * 1.2f, paint)
        return bitmap
    }

    private class Case(val title: String, val width: Int, val build: (WidgetSettings) -> Pair<RemoteViews, Int>)

    private val tiles by lazy {
        listOf("Alfred" to 200f, "Atlas" to 95f, "Link" to 140f, "Nova" to 300f, "Echo" to 30f, "Sage" to 260f)
            .mapIndexed { slot, (name, hue) -> DockTile(slot, name, sample(hue), name.take(2).uppercase()) }
    }

    private fun draw(views: RemoteViews, widthDp: Int, heightDp: Int): Bitmap {
        val view = views.apply(app, FrameLayout(app))
        view.measure(View.MeasureSpec.makeMeasureSpec(px(widthDp), View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(px(heightDp), View.MeasureSpec.EXACTLY))
        view.layout(0, 0, px(widthDp), px(heightDp))
        return Bitmap.createBitmap(px(widthDp), px(heightDp), Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
    }

    @Test fun rendersEveryThemeAtCompactAndExpandedSizes() {
        val dir = File("build/widget-gallery").apply { mkdirs() }
        val cases = listOf(
            Case("Agent Dock, compact 240x110", 240) { s -> buildDock(app, s, 240, 110, tiles.take(3), null, null, null, null) to 110 },
            Case("Agent Dock, expanded 340x300", 340) { s -> buildDock(app, s, 340, 300, tiles, null, null, null, null) to 300 },
            Case("Agent Dock list, 180x300", 180) { s -> buildDock(app, s.copy(layout = WidgetLayout.LIST), 180, 300, tiles.take(4), null, null, null, null) to 300 },
            Case("Launcher, compact 240x56", 240) { s -> LauncherWidget.build(app, 240, 56, s, interactive = false) to 56 },
            Case("Launcher, expanded 240x120", 240) { s -> LauncherWidget.build(app, 240, 120, s, interactive = false) to 120 },
        )
        for (theme in WidgetTheme.entries) {
            val settings = WidgetSettings(appearance = WidgetAppearance.DARK, showPrivateContent = true).forTheme(theme)
            val widgets = cases.map { Triple(it.title, it.width, it.build(settings)) }
            val margin = px(16)
            val titleHeight = px(26)
            val sheet = Bitmap.createBitmap(px(380), margin + widgets.sumOf { titleHeight + px(it.third.second) + margin } + titleHeight, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(sheet)
            val wallpaper = Paint().apply {
                shader = LinearGradient(0f, 0f, sheet.width.toFloat(), sheet.height.toFloat(),
                    intArrayOf(0xFF34476F.toInt(), 0xFF7B4B73.toInt(), 0xFFD98A5B.toInt()), null, Shader.TileMode.CLAMP)
            }
            canvas.drawRect(0f, 0f, sheet.width.toFloat(), sheet.height.toFloat(), wallpaper)
            val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt(); textSize = px(12).toFloat() }
            var y = margin
            for ((title, width, built) in widgets) {
                canvas.drawText("${theme.name}: $title", margin.toFloat(), y + px(16).toFloat(), label)
                y += titleHeight
                canvas.drawBitmap(draw(built.first, width, built.second), margin.toFloat(), y.toFloat(), null)
                y += px(built.second) + margin
            }
            canvas.drawText("Simulated render with sample pictures. Not a launcher screenshot.", margin.toFloat(), y + px(16).toFloat(), label)
            val file = File(dir, "widgets-${theme.key}.png")
            file.outputStream().use { sheet.compress(Bitmap.CompressFormat.PNG, 100, it) }
            assertTrue(file.length() > 1000)
        }
    }
}
