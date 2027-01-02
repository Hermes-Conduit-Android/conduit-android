package app.conduit.android.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.*
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.conduit.android.data.PhonePermissionCopy
import app.conduit.android.data.SetupPrompt
import app.conduit.android.data.tr
import app.conduit.android.ui.theme.ConduitAccentButton
import app.conduit.android.ui.theme.ConduitColors
import com.google.mlkit.vision.barcode.*
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import kotlinx.coroutines.delay
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

private enum class CameraAccess { Checking, Allowed, Denied, Unsupported }

/** Code scanner sheet, for QR codes unless [formats] says otherwise (iOS `DashboardCodeScannerSheet`): rounded preview with pinch-to-zoom, tap-to-focus, Settings prompt on denial, floating unreadable pill, and optional Ask Hermes prompt. */
@Composable
fun CodeScannerSheet(
    onCode: (String) -> Boolean,
    onClose: () -> Unit,
    title: String = tr("Scan Code"),
    hint: String = tr("Point the camera at the code Hermes shows."),
    unreadableText: String = tr("That code isn't a dashboard address."),
    unsupportedText: String = tr("This device can't scan codes. Type or paste the address instead."),
    asksHermesForCode: Boolean = false,
    formats: Int = Barcode.FORMAT_QR_CODE,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val currentOnCode by rememberUpdatedState(onCode)
    val hasCamera = remember(context) { context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY) }
    val hasPermission = { ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED }

    var access by remember(hasCamera) {
        mutableStateOf(if (!hasCamera) CameraAccess.Unsupported else if (hasPermission()) CameraAccess.Allowed else CameraAccess.Checking)
    }
    var showsUnreadable by remember { mutableStateOf(false) }
    var unreadableCount by remember { mutableIntStateOf(0) }
    val lastRead = remember { AtomicReference<String?>(null) }

    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        access = if (granted) CameraAccess.Allowed else CameraAccess.Denied
    }
    LaunchedEffect(Unit) { if (access == CameraAccess.Checking) launcher.launch(Manifest.permission.CAMERA) }
    DisposableEffect(lifecycleOwner, hasCamera) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && hasCamera && access == CameraAccess.Denied && hasPermission()) access = CameraAccess.Allowed
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(unreadableCount) {
        if (unreadableCount == 0) return@LaunchedEffect
        delay(3_000)
        showsUnreadable = false
        lastRead.set(null)
    }

    InfoPage(title = title, onBack = onClose) {
        Box(
            modifier = Modifier.fillMaxWidth().height(320.dp).clip(RoundedCornerShape(24.dp)).background(Color.Black.copy(alpha = 0.85f)),
            contentAlignment = Alignment.Center,
        ) {
            when (access) {
                CameraAccess.Checking -> CircularProgressIndicator(color = Color.White)
                CameraAccess.Allowed -> ScannerPreview(
                    lifecycleOwner = lifecycleOwner,
                    description = "$title. $hint",
                    formats = formats,
                    lastRead = lastRead,
                    onCode = { currentOnCode(it) },
                    onUnreadable = { showsUnreadable = true; unreadableCount += 1 },
                    onUnsupported = { access = CameraAccess.Unsupported },
                )
                CameraAccess.Denied -> CameraNotice(PhonePermissionCopy.scanner()) {
                    runCatching {
                        context.startActivity(
                            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    }
                }
                CameraAccess.Unsupported -> CameraNotice(unsupportedText, onOpenSettings = null)
            }
            androidx.compose.animation.AnimatedVisibility(
                visible = showsUnreadable, enter = fadeIn(), exit = fadeOut(),
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 14.dp, start = 16.dp, end = 16.dp),
            ) {
                Text(
                    text = unreadableText, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold,
                    color = Color.White, textAlign = TextAlign.Center,
                    modifier = Modifier.clip(CircleShape).background(Color.Black.copy(alpha = 0.6f))
                        .padding(horizontal = 14.dp, vertical = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
        }
        Text(hint, style = MaterialTheme.typography.bodySmall, color = ConduitColors.TextSecondary, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp))
        if (asksHermesForCode) AskHermesPrompt(SetupPrompt.SIGN_IN_CODE)
    }
}

@OptIn(ExperimentalGetImage::class)
@Composable
private fun ScannerPreview(
    lifecycleOwner: LifecycleOwner,
    description: String,
    formats: Int,
    lastRead: AtomicReference<String?>,
    onCode: (String) -> Boolean,
    onUnreadable: () -> Unit,
    onUnsupported: () -> Unit,
) {
    val handled = remember { AtomicBoolean(false) }
    val disposed = remember { AtomicBoolean(false) }
    val executor = remember { Executors.newSingleThreadExecutor() }
    val scanner = remember { BarcodeScanning.getClient(BarcodeScannerOptions.Builder().setBarcodeFormats(formats).build()) }
    val boundProvider = remember { AtomicReference<ProcessCameraProvider?>(null) }
    DisposableEffect(Unit) {
        onDispose { disposed.set(true); boundProvider.getAndSet(null)?.unbindAll(); executor.shutdown(); scanner.close() }
    }
    AndroidView(
        modifier = Modifier.fillMaxSize().semantics { contentDescription = description },
        factory = { ctx ->
            val previewView = PreviewView(ctx)
            var camera: Camera? = null
            var zoomed = false
            val scaleDetector = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScaleBegin(d: ScaleGestureDetector): Boolean { zoomed = true; return true }
                override fun onScale(d: ScaleGestureDetector): Boolean {
                    val z = camera?.cameraInfo?.zoomState?.value ?: return false
                    camera?.cameraControl?.setZoomRatio((z.zoomRatio * d.scaleFactor).coerceIn(z.minZoomRatio, z.maxZoomRatio))
                    return true
                }
            })
            previewView.setOnTouchListener { view, event ->
                if (event.action == MotionEvent.ACTION_DOWN) zoomed = false
                scaleDetector.onTouchEvent(event)
                if (event.action == MotionEvent.ACTION_UP && !zoomed) {
                    camera?.cameraControl?.startFocusAndMetering(FocusMeteringAction.Builder(previewView.meteringPointFactory.createPoint(event.x, event.y)).build())
                    lastRead.set(null)
                    view.performClick()
                }
                true
            }
            val providerFuture = ProcessCameraProvider.getInstance(ctx)
            providerFuture.addListener({
                if (disposed.get()) return@addListener
                runCatching {
                    val provider = providerFuture.get()
                    val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
                    val analysis = ImageAnalysis.Builder().setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
                    analysis.setAnalyzer(executor) { proxy ->
                        val img = if (disposed.get()) null else proxy.image
                        if (img == null) return@setAnalyzer proxy.close()
                        scanner.process(InputImage.fromMediaImage(img, proxy.imageInfo.rotationDegrees))
                            .addOnSuccessListener { codes ->
                                val raw = codes.firstOrNull()?.rawValue
                                if (raw != null && raw != lastRead.get() && handled.compareAndSet(false, true)) {
                                    lastRead.set(raw)
                                    if (!onCode(raw)) { handled.set(false); onUnreadable() }
                                }
                            }
                            .addOnCompleteListener { proxy.close() }
                    }
                    provider.unbindAll()
                    camera = provider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
                    boundProvider.set(provider)
                }.onFailure { onUnsupported() }
            }, ContextCompat.getMainExecutor(ctx))
            previewView
        },
    )
}

@Composable
private fun CameraNotice(text: String, onOpenSettings: (() -> Unit)?) {
    Column(Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Icon(Icons.Rounded.PhotoCamera, contentDescription = null, tint = Color.White.copy(alpha = 0.8f), modifier = Modifier.size(28.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium, color = Color.White, textAlign = TextAlign.Center)
        if (onOpenSettings != null) ConduitAccentButton(tr("Open Settings"), onClick = onOpenSettings)
    }
}
