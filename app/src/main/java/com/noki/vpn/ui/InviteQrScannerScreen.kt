package com.noki.vpn.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import com.google.mlkit.vision.barcode.BarcodeScanner
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import com.noki.vpn.AppDestination
import com.noki.vpn.AppUiState
import com.noki.vpn.DevicePairingLink
import com.noki.vpn.MainViewModel
import com.noki.vpn.R
import com.noki.vpn.data.AppLanguage
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

@Composable
fun InviteQrScannerScreen(
    state: AppUiState,
    viewModel: MainViewModel,
) {
    if (state.currentDestination != AppDestination.INVITE_QR_SCANNER || !state.isAuthenticated ||
        state.currentDeviceAccessRole.equals("invited", ignoreCase = true)) return
    val language = state.personalizationSettings.language
    val context = LocalContext.current
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    fun cameraGranted() = ContextCompat.checkSelfPermission(context,
        Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    // Keep the denial message off screen while Android is asking for permission.
    var hasCameraPermission by remember { mutableStateOf<Boolean?>(if (cameraGranted()) true else null) }
    var cameraError by remember { mutableStateOf(false) }
    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasCameraPermission = granted
    }

    LaunchedEffect(Unit) {
        if (hasCameraPermission == null) {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }
    LaunchedEffect(lifecycle) {
        if (lifecycle == Lifecycle.State.RESUMED && hasCameraPermission != null) {
            hasCameraPermission = cameraGranted()
        }
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(NokiBgBase),
    ) {
        val previewSize = minOf(maxWidth - 42.dp, maxHeight - 225.dp, 360.dp).coerceAtLeast(190.dp)
        Column(
            modifier = Modifier
                .align(Alignment.Center)
                .widthIn(max = 480.dp)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 21.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (hasCameraPermission == false || cameraError) {
                InviteQrCameraUnavailable(
                    language = language,
                    onOpenSettings = if (hasCameraPermission == false) ({
                        context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.fromParts("package", context.packageName, null)))
                    }) else null,
                    onCreateInvite = {
                        if (viewModel.uiState.currentDestination == AppDestination.INVITE_QR_SCANNER) {
                            viewModel.goBack()
                            viewModel.createDeviceInvite()
                        }
                    },
                )
            } else {
                Text(
                    text = tr(language, "Сканировать QR-код", "Scan QR code"),
                    color = MaterialTheme.colorScheme.onBackground,
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center,
                )
                Text(
                    text = tr(
                        language,
                        "Наведите камеру на QR-код с экрана входа нового устройства.",
                        "Point the camera at the QR code on the new device’s sign-in screen.",
                    ),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center,
                )
                if (hasCameraPermission == true && lifecycle == Lifecycle.State.RESUMED) {
                    InviteQrCameraPreview(
                        size = previewSize,
                        onCameraError = { cameraError = true },
                        onInviteCode = { raw ->
                            if (viewModel.uiState.currentDestination == AppDestination.INVITE_QR_SCANNER) {
                                viewModel.reviewDevicePairing(DevicePairingLink.parse(raw))
                            }
                        },
                    )
                }
            }
            SecondaryButton(
                text = tr(language, "Назад", "Back"),
                modifier = Modifier.fillMaxWidth(),
                onClick = viewModel::goBack,
            )
        }
    }
}

@Composable
private fun InviteQrCameraPreview(
    size: Dp,
    onCameraError: () -> Unit,
    onInviteCode: (String) -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val mainExecutor = remember(context) { ContextCompat.getMainExecutor(context) }
    val cameraExecutor = remember { Executors.newSingleThreadExecutor() }
    val handled = remember { AtomicBoolean(false) }
    val scanner = remember {
        val options = BarcodeScannerOptions.Builder()
            .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
            .build()
        BarcodeScanning.getClient(options)
    }
    val previewView = remember {
        PreviewView(context).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            scanner.close()
            cameraExecutor.shutdown()
        }
    }

    DisposableEffect(previewView, lifecycleOwner) {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(context)
        var disposed = false
        var release: (() -> Unit)? = null
        val bindCamera = Runnable {
            if (disposed) return@Runnable
            val cameraProvider = runCatching { cameraProviderFuture.get() }.getOrElse {
                onCameraError()
                return@Runnable
            }
            val preview = Preview.Builder()
                .build()
                .also { it.setSurfaceProvider(previewView.surfaceProvider) }
            val analyzer = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
                .also { analysis ->
                    analysis.setAnalyzer(
                        cameraExecutor,
                        InviteQrAnalyzer(
                            scanner = scanner,
                            mainExecutor = mainExecutor,
                            handled = handled,
                            onInviteCode = { if (!disposed) onInviteCode(it) },
                        ),
                    )
                }

            release = {
                analyzer.clearAnalyzer()
                cameraProvider.unbind(preview, analyzer)
            }
            runCatching {
                val camera = if (cameraProvider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA))
                    CameraSelector.DEFAULT_BACK_CAMERA else CameraSelector.DEFAULT_FRONT_CAMERA
                cameraProvider.bindToLifecycle(
                    lifecycleOwner,
                    camera,
                    preview,
                    analyzer,
                )
            }.onFailure { onCameraError() }
        }
        cameraProviderFuture.addListener(bindCamera, mainExecutor)
        onDispose {
            disposed = true
            handled.set(true)
            release?.invoke()
        }
    }

    Box(
        modifier = Modifier
            .size(size)
            .clip(RoundedCornerShape(24.dp))
            .background(nokiPanelColor(NokiBgLighter))
            .border(BorderStroke(1.dp, NokiStroke), RoundedCornerShape(24.dp)),
        contentAlignment = Alignment.Center,
    ) {
        AndroidView(
            factory = { previewView },
            modifier = Modifier.fillMaxSize(),
        )
        Box(
            modifier = Modifier
                .size(size * .76f)
                .border(BorderStroke(2.dp, NokiAccentPrimary), RoundedCornerShape(22.dp)),
        )
    }
}

@Composable
internal fun InviteQrCameraUnavailable(
    language: AppLanguage,
    onOpenSettings: (() -> Unit)?,
    onCreateInvite: () -> Unit,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Icon(
            painter = painterResource(R.drawable.personalization_avatar_gallery_icon),
            contentDescription = null,
            modifier = Modifier.size(44.dp),
            tint = NokiTextPrimary,
        )
        Text(
            text = if (onOpenSettings != null) {
                tr(language, "Нет доступа к камере", "Camera access denied")
            } else {
                tr(language, "Камера недоступна", "Camera unavailable")
            },
            color = NokiTextPrimary,
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
        )
        if (onOpenSettings != null) {
            Text(
                text = tr(
                    language,
                    "Чтобы отсканировать QR-код нового устройства, разрешите Noki доступ к камере в настройках Android.",
                    "Allow Noki to use the camera in Android settings to scan the QR code on the new device.",
                ),
                color = NokiTextSecondary,
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
            )
            NokiActionButton(tr(language, "Открыть настройки", "Open settings"), onOpenSettings)
        }
        Text(
            text = tr(
                language,
                "Чтобы подключиться без камеры, создайте код приглашения здесь и введите его на новом устройстве.",
                "To connect without a camera, create an invite code here and enter it on the new device.",
            ),
            color = NokiTextSecondary,
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
        )
        NokiActionButton(
            text = tr(language, "Создать код приглашения", "Create invite code"),
            onClick = onCreateInvite,
            primary = onOpenSettings == null,
        )
    }
}

private class InviteQrAnalyzer(
    private val scanner: BarcodeScanner,
    private val mainExecutor: Executor,
    private val handled: AtomicBoolean,
    private val onInviteCode: (String) -> Unit,
) : ImageAnalysis.Analyzer {

    @androidx.annotation.OptIn(ExperimentalGetImage::class)
    override fun analyze(imageProxy: ImageProxy) {
        if (handled.get()) {
            imageProxy.close()
            return
        }
        val mediaImage = imageProxy.image
        if (mediaImage == null) {
            imageProxy.close()
            return
        }
        val image = InputImage.fromMediaImage(mediaImage, imageProxy.imageInfo.rotationDegrees)
        scanner.process(image)
            .addOnSuccessListener { barcodes ->
                val rawValue = barcodes.firstNotNullOfOrNull { barcode ->
                    barcode.rawValue?.takeIf { it.isNotBlank() }
                }
                if (rawValue != null && handled.compareAndSet(false, true)) {
                    mainExecutor.execute {
                        onInviteCode(rawValue)
                    }
                }
            }
            .addOnCompleteListener {
                imageProxy.close()
            }
    }
}
