package app.conduit.android.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.conduit.android.data.tr
import app.conduit.android.ui.theme.ConduitColors
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.common.InputImage
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The camera sheet that reads a sign-in code (iOS `DashboardCodeScannerSheet`,
 * CodeScanPurpose.signIn): a connect link or a plain dashboard address,
 * taken as soon as it is seen. [onCode] returns false for a code Conduit
 * can't sign in to, and the sheet keeps looking, saying so. Pair a Computer
 * brings its own words (iOS CodeScanPurpose.pairComputer).
 */
@OptIn(ExperimentalGetImage::class)
@Composable
fun CodeScannerSheet(
    onCode: (String) -> Boolean,
    onClose: () -> Unit,
    title: String = tr("Scan Code"),
    hint: String = tr("Point the camera at the code Hermes shows. For an address shown as text, tap it."),
    unreadableText: String = tr("That code isn't a dashboard address."),
    unsupportedText: String = tr("This device can't scan codes. Type or paste the address instead."),
) {
    BackHandler(onBack = onClose)
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var granted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        )
    }
    var asked by remember { mutableStateOf(false) }
    var unreadable by remember { mutableStateOf(false) }
    var unsupported by remember { mutableStateOf(false) }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { result ->
        asked = true
        granted = result
        if (!result) unsupported = true
    }
    LaunchedEffect(Unit) {
        if (!granted) permissionLauncher.launch(Manifest.permission.CAMERA)
    }
    val executor = remember { Executors.newSingleThreadExecutor() }
    val scanner = remember {
        BarcodeScanning.getClient(
            BarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build()
        )
    }
    DisposableEffect(Unit) {
        onDispose {
            executor.shutdown()
            scanner.close()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(ConduitColors.Background)
            .safeDrawingPadding()
            .padding(24.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                title,
                color = ConduitColors.TextPrimary,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onClose) { Text(tr("Cancel")) }
        }
        Text(
            hint,
            color = ConduitColors.TextSecondary,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(top = 8.dp, bottom = 16.dp),
        )
        when {
            granted && !unsupported -> {
                val handled = remember { AtomicBoolean(false) }
                AndroidView(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    factory = { ctx ->
                        val previewView = PreviewView(ctx)
                        val providerFuture = ProcessCameraProvider.getInstance(ctx)
                        providerFuture.addListener(
                            {
                                try {
                                    val provider = providerFuture.get()
                                    val preview = Preview.Builder().build().also {
                                        it.setSurfaceProvider(previewView.surfaceProvider)
                                    }
                                    val analysis = ImageAnalysis.Builder()
                                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                                        .build()
                                    analysis.setAnalyzer(executor) { proxy ->
                                        val mediaImage = proxy.image
                                        if (mediaImage == null) {
                                            proxy.close()
                                        } else {
                                            val input = InputImage.fromMediaImage(mediaImage, proxy.imageInfo.rotationDegrees)
                                            scanner.process(input)
                                                .addOnSuccessListener { barcodes ->
                                                    val raw = barcodes.firstOrNull()?.rawValue
                                                    if (raw != null && handled.compareAndSet(false, true)) {
                                                        if (!onCode(raw)) {
                                                            handled.set(false)
                                                            unreadable = true
                                                        }
                                                    }
                                                }
                                                .addOnCompleteListener { proxy.close() }
                                        }
                                    }
                                    provider.unbindAll()
                                    provider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
                                } catch (t: Throwable) {
                                    unsupported = true
                                }
                            },
                            ContextCompat.getMainExecutor(ctx),
                        )
                        previewView
                    },
                )
            }
            asked || unsupported -> Text(
                unsupportedText,
                color = ConduitColors.TextSecondary,
                style = MaterialTheme.typography.bodyMedium,
            )
            else -> Spacer(Modifier.weight(1f))
        }
        if (unreadable) {
            Text(
                unreadableText,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(top = 12.dp),
            )
        }
    }
}
