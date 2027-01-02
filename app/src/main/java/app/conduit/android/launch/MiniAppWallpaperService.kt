package app.conduit.android.launch

import android.service.wallpaper.WallpaperService
import android.view.SurfaceHolder
import app.conduit.android.data.MiniAppStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The live wallpaper the user picks in Android's wallpaper picker: it draws
 * the mini app that set the Quick Settings tile (its colour, icon, title and
 * label, [MiniAppShowcase]) and redraws when that app changes. Nothing moves,
 * so it costs no battery; without an app it draws Conduit.
 */
class MiniAppWallpaperService : WallpaperService() {
    override fun onCreateEngine(): Engine = ShowcaseEngine()

    private inner class ShowcaseEngine : Engine() {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        private var shown: MiniAppShowcase.Shown? = null
        private var visible = false
        private var width = 0
        private var height = 0

        override fun onCreate(surfaceHolder: SurfaceHolder) {
            super.onCreate(surfaceHolder)
            scope.launch { MiniAppStore.revision.collect { load() } }
        }

        override fun onSurfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            this.width = width
            this.height = height
            draw()
        }

        override fun onVisibilityChanged(visible: Boolean) {
            this.visible = visible
            if (visible) draw()
        }

        override fun onDestroy() {
            scope.cancel()
            super.onDestroy()
        }

        /** Reads what to draw off the main thread, then draws it. */
        private suspend fun load() {
            shown = withContext(Dispatchers.IO) { MiniAppShowcase.shown(this@MiniAppWallpaperService) }
            draw()
        }

        private fun draw() {
            val current = shown ?: return
            if (!visible || width <= 0 || height <= 0) return
            val canvas = surfaceHolder.lockCanvas() ?: return
            try {
                MiniAppShowcase.paint(canvas, width, height, current)
            } finally {
                surfaceHolder.unlockCanvasAndPost(canvas)
            }
        }
    }
}
