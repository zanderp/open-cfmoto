package dev.zanderp.opencfmoto

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import android.widget.Button
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class QrScanActivity : AppCompatActivity() {
    companion object {
        const val RESULT_QR = "qr_url"
    }

    private val analyzerExecutor = Executors.newSingleThreadExecutor()
    private val scanner = BarcodeScanning.getClient()
    private val handled = AtomicBoolean(false)
    private var camera: Camera? = null
    private var torchOn = false
    /** startCamera() already ran (it binds asynchronously; don't bind twice from onResume). */
    private var cameraStarted = false
    /** Camera permission was asked in this screen, so a refusal now means "open settings". */
    private var askedCamera = false

    private val photoPicker = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) decodePhoto(uri)
    }

    private val cameraPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) startCamera() else showCameraNeeded()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Light status icons over the camera, dark navigation icons over the white sheet.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
        )
        setContentView(R.layout.activity_qr_scan)
        val topBar = findViewById<View>(R.id.qr_top_bar)
        val sheet = findViewById<View>(R.id.qr_sheet)
        val topPad = topBar.paddingTop
        val bottomPad = sheet.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.qr_root)) { _, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            topBar.setPadding(topBar.paddingLeft, topPad + b.top, topBar.paddingRight, topBar.paddingBottom)
            sheet.setPadding(sheet.paddingLeft, sheet.paddingTop, sheet.paddingRight, bottomPad + b.bottom)
            insets
        }
        // Keep the viewfinder centred in the camera area above the sheet.
        val frame = findViewById<ScanFrameView>(R.id.scan_frame)
        findViewById<View>(R.id.qr_bottom).addOnLayoutChangeListener { v, _, top, _, _, _, _, _, _ ->
            frame.bottomInset = (v.parent as View).height - top
        }

        findViewById<View>(R.id.qr_back).setOnClickListener { finish() }
        findViewById<ImageButton>(R.id.qr_torch).setOnClickListener { toggleTorch() }
        findViewById<Button>(R.id.btn_qr_photo).setOnClickListener {
            photoPicker.launch("image/*")
        }
        findViewById<Button>(R.id.btn_manual_wifi).setOnClickListener {
            ManualWifiPairing.show(this) { raw, _ ->
                if (!handled.compareAndSet(false, true)) return@show
                setResult(RESULT_OK, Intent().putExtra(RESULT_QR, raw))
                finish()
            }
        }
        findViewById<View>(R.id.qr_grant_camera).setOnClickListener {
            if (askedCamera && !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) {
                SetupHelper.openAppSettings(this)
            } else {
                askedCamera = true
                cameraPermission.launch(Manifest.permission.CAMERA)
            }
        }
        if (SetupHelper.isGranted(this, Manifest.permission.CAMERA)) {
            startCamera()
        } else {
            askedCamera = true
            cameraPermission.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onResume() {
        super.onResume()
        // Back from app settings with the camera now allowed.
        if (!cameraStarted && SetupHelper.isGranted(this, Manifest.permission.CAMERA)) startCamera()
    }

    override fun onDestroy() {
        analyzerExecutor.shutdown()
        scanner.close()
        super.onDestroy()
    }

    /** No camera: say why in the sheet and offer to allow it (photo / manual entry still work). */
    private fun showCameraNeeded() {
        findViewById<TextView>(R.id.hint).setText(R.string.qr_camera_needed)
        findViewById<View>(R.id.qr_grant_camera).visibility = View.VISIBLE
        findViewById<View>(R.id.qr_zoom).visibility = View.INVISIBLE
    }

    private fun startCamera() {
        cameraStarted = true
        findViewById<TextView>(R.id.hint).setText(R.string.qr_sheet_hint)
        findViewById<View>(R.id.qr_grant_camera).visibility = View.GONE
        findViewById<View>(R.id.qr_zoom).visibility = View.VISIBLE
        val previewView = findViewById<PreviewView>(R.id.preview_view)
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            val provider = providerFuture.get()
            val preview = Preview.Builder().build().also {
                it.surfaceProvider = previewView.surfaceProvider
            }
            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
            analysis.setAnalyzer(analyzerExecutor) { proxy -> analyze(proxy) }
            try {
                provider.unbindAll()
                camera = provider.bindToLifecycle(
                    this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis,
                )
                setupZoomButtons()
                findViewById<View>(R.id.qr_torch).visibility =
                    if (camera?.cameraInfo?.hasFlashUnit() == true) View.VISIBLE else View.INVISIBLE
            } catch (e: Exception) {
                findViewById<TextView>(R.id.hint).text = "Camera bind failed: ${e.message}"
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun setupZoomButtons() {
        findViewById<Button>(R.id.btn_zoom_1x).setOnClickListener { setZoom(1f) }
        findViewById<Button>(R.id.btn_zoom_2x).setOnClickListener { setZoom(2f) }
        findViewById<Button>(R.id.btn_zoom_3x).setOnClickListener { setZoom(3f) }
        highlightZoom(1f)
    }

    private fun setZoom(ratio: Float) {
        val cam = camera ?: return
        val state = cam.cameraInfo.zoomState.value ?: return
        val clamped = ratio.coerceIn(state.minZoomRatio, state.maxZoomRatio)
        cam.cameraControl.setZoomRatio(clamped)
        highlightZoom(ratio)
    }

    /** Selected zoom step: white pill with ink text; the others stay clear over the scrim. */
    private fun highlightZoom(ratio: Float) {
        val steps = mapOf(R.id.btn_zoom_1x to 1f, R.id.btn_zoom_2x to 2f, R.id.btn_zoom_3x to 3f)
        val selectedLabel = getString(R.string.settings_selected)
        for ((id, value) in steps) {
            val on = value == ratio
            findViewById<MaterialButton>(id).apply {
                backgroundTintList = ColorStateList.valueOf(if (on) Color.WHITE else Color.TRANSPARENT)
                setTextColor(if (on) ContextCompat.getColor(context, R.color.ink) else Color.WHITE)
                ViewCompat.setStateDescription(this, if (on) selectedLabel else null)
            }
        }
    }

    private fun toggleTorch() {
        val cam = camera ?: return
        torchOn = !torchOn
        cam.cameraControl.enableTorch(torchOn)
        findViewById<ImageButton>(R.id.qr_torch).imageTintList = ColorStateList.valueOf(
            if (torchOn) ContextCompat.getColor(this, R.color.accent) else Color.WHITE,
        )
    }

    /** A QR was read: a short buzz, then hand it back. */
    private fun deliver(qr: String) {
        val feedback = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            HapticFeedbackConstants.CONFIRM
        } else {
            HapticFeedbackConstants.VIRTUAL_KEY
        }
        window.decorView.performHapticFeedback(feedback)
        setResult(RESULT_OK, Intent().putExtra(RESULT_QR, qr))
        finish()
    }

    private fun decodePhoto(uri: Uri) {
        if (!handled.compareAndSet(false, true)) return
        try {
            val image = InputImage.fromFilePath(this, uri)
            scanner.process(image)
                .addOnSuccessListener { barcodes ->
                    val qr = barcodes.firstOrNull { it.format == Barcode.FORMAT_QR_CODE }?.rawValue
                    if (qr != null) {
                        deliver(qr)
                    } else {
                        handled.set(false)
                        Toast.makeText(this, getString(R.string.main_invalid_qr), Toast.LENGTH_LONG).show()
                    }
                }
                .addOnFailureListener {
                    handled.set(false)
                    Toast.makeText(this, it.message ?: "QR photo failed", Toast.LENGTH_LONG).show()
                }
        } catch (e: Exception) {
            handled.set(false)
            Toast.makeText(this, e.message ?: "QR photo failed", Toast.LENGTH_LONG).show()
        }
    }

    @SuppressLint("UnsafeOptInUsageError")
    private fun analyze(proxy: ImageProxy) {
        if (handled.get()) {
            proxy.close()
            return
        }
        val media = proxy.image
        if (media == null) {
            proxy.close()
            return
        }
        val image = InputImage.fromMediaImage(media, proxy.imageInfo.rotationDegrees)
        scanner.process(image)
            .addOnSuccessListener { barcodes ->
                val qr = barcodes.firstOrNull { it.format == Barcode.FORMAT_QR_CODE }?.rawValue
                if (qr != null && handled.compareAndSet(false, true)) {
                    deliver(qr)
                }
            }
            .addOnCompleteListener { proxy.close() }
    }
}
