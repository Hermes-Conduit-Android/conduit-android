package app.conduit.android.launch

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import app.conduit.android.data.tr
import app.conduit.android.ui.AppLanguageController
import app.conduit.android.ui.CodeScannerSheet
import app.conduit.android.ui.ConduitTheme
import app.conduit.android.ui.theme.ConduitBackdrop
import com.google.mlkit.vision.barcode.common.Barcode

/** Conduit's code scanner for `hermes.device.scan()`: the page gets the code's text and never sees the camera. */
class MiniAppScanActivity : ComponentActivity() {
    override fun attachBaseContext(newBase: Context) = super.attachBaseContext(AppLanguageController.wrap(newBase))

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            ConduitTheme {
                ConduitBackdrop {
                    CodeScannerSheet(
                        onCode = { code ->
                            setResult(RESULT_OK, Intent().putExtra(EXTRA_CODE, code))
                            finish()
                            true
                        },
                        onClose = ::finish,
                        hint = tr("Point the camera at a barcode or QR code."),
                        unsupportedText = tr("This device can't scan codes."),
                        formats = Barcode.FORMAT_ALL_FORMATS,
                    )
                }
            }
        }
    }

    companion object {
        const val EXTRA_CODE = "code"
    }
}
