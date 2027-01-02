package app.conduit.android.launch

import android.content.Context
import android.graphics.Canvas
import android.service.dreams.DreamService
import android.view.View

/**
 * The screensaver the user picks in Android's own settings (Screen saver or
 * Daydream): it shows the mini app that set the Quick Settings tile, the same
 * way the live wallpaper does ([MiniAppShowcase]). Any touch or key wakes the
 * phone as usual; the screensaver takes no touches of its own.
 */
class MiniAppDreamService : DreamService() {
    override fun onDreamingStarted() {
        super.onDreamingStarted()
        setContentView(MiniAppShowcaseView(this))
    }
}

/** Fills the screensaver with the mini app's colour, icon, title and label. */
internal class MiniAppShowcaseView(context: Context) : View(context) {
    private var shown = MiniAppShowcase.shown(context)

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        shown = MiniAppShowcase.shown(context)
        contentDescription = listOfNotNull(shown.title, shown.label).joinToString(", ")
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        MiniAppShowcase.paint(canvas, width, height, shown)
    }
}
