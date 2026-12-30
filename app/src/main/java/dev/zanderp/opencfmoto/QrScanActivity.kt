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
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Connects a bike in two steps. First a light page to choose how to read the dash QR — scan it,
 * import a photo of it, or type the Wi-Fi by hand. The camera page only opens (and the camera only
 * starts) after "Scan"; back from it returns to the choices. With [EXTRA_CAMERA] (the home "Scan"
 * tile, since "Connect" already opens the choices) it opens straight on the camera and back leaves.
 * Every path hands the raw QR back as [RESULT_QR].
 */
class QrScanActivity : AppCompatActivity() {
    companion object {
        const val RESULT_QR = "qr_url"
        /** Open on the camera, skipping the choices; back then closes the scanner. */
        const val EXTRA_CAMERA = "camera"
        private const val STATE_CAMERA = "camera_page"
    }

    private val analyzerExecutor = Executors.newSingleThreadExecutor()
    private val scanner = BarcodeScanning.getClient()
    private val handled = AtomicBoolean(false)
    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var torchOn = false
    /** startCamera() already ran (it binds asynchronously; don't bind twice from onResume). */
    private var cameraStarted = false
    /** Camera permission was asked in this screen, so a refusal now means "open settings". */
    private var askedCamera = false

    private lateinit var choosePage: View
    private lateinit var cameraPage: View
    /** On step 2 (the camera), even while the slide to it is still running. */
    private var onCamera = false
    /** Opened with [EXTRA_CAMERA]: there are no choices behind the camera. */
    private var cameraOnly = false

    /** Back on the camera page returns to the choices instead of leaving. */
    private val backToChoices = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = showChoices()
    }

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
        enableLightEdgeToEdge()
        setContentView(R.layout.activity_qr_scan)
        choosePage = findViewById(R.id.qr_choose_page)
        cameraPage = findViewById(R.id.qr_camera_page)
        val topBar = findViewById<View>(R.id.qr_top_bar)
        val bottom = findViewById<View>(R.id.qr_bottom)
        val topPad = topBar.paddingTop
        val bottomPad = bottom.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.qr_root)) { _, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            choosePage.setPadding(b.left, b.top, b.right, b.bottom)
            topBar.setPadding(topBar.paddingLeft, topPad + b.top, topBar.paddingRight, topBar.paddingBottom)
            bottom.setPadding(bottom.paddingLeft, bottom.paddingTop, bottom.paddingRight, bottomPad + b.bottom)
            insets
        }
        // Keep the viewfinder centred in the camera area above the help text and zoom.
        val frame = findViewById<ScanFrameView>(R.id.scan_frame)
        bottom.addOnLayoutChangeListener { v, _, top, _, _, _, _, _, _ ->
            frame.bottomInset = (v.parent as View).height - top
        }
        onBackPressedDispatcher.addCallback(this, backToChoices)

        // Step 1: the choices.
        findViewById<View>(R.id.qr_choose_back).setOnClickListener {
            it.navHaptic()
            finish()
        }
        findViewById<View>(R.id.qr_opt_scan).setOnClickListener { showCamera() }
        findViewById<View>(R.id.btn_qr_photo).setOnClickListener {
            photoPicker.launch("image/*")
        }
        findViewById<View>(R.id.btn_manual_wifi).setOnClickListener {
            ManualWifiPairing.show(this) { raw, _ ->
                if (!handled.compareAndSet(false, true)) return@show
                setResult(RESULT_OK, Intent().putExtra(RESULT_QR, raw))
                finish()
            }
        }

        // Step 2: the camera.
        findViewById<View>(R.id.qr_back).setOnClickListener {
            it.navHaptic()
            if (cameraOnly) finish() else showChoices()
        }
        findViewById<ImageButton>(R.id.qr_torch).setOnClickListener { toggleTorch() }
        findViewById<View>(R.id.btn_zoom_1x).setOnClickListener { setZoom(1f) }
        findViewById<View>(R.id.btn_zoom_2x).setOnClickListener { setZoom(2f) }
        findViewById<View>(R.id.btn_zoom_3x).setOnClickListener { setZoom(3f) }
        findViewById<View>(R.id.qr_grant_camera).setOnClickListener {
            if (askedCamera && !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) {
                SetupHelper.openAppSettings(this)
            } else {
                askedCamera = true
                cameraPermission.launch(Manifest.permission.CAMERA)
            }
        }

        cameraOnly = intent.getBooleanExtra(EXTRA_CAMERA, false)
        if (cameraOnly || savedInstanceState?.getBoolean(STATE_CAMERA) == true) showCamera()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_CAMERA, onCamera)
    }

    override fun onResume() {
        super.onResume()
        // Back from app settings with the camera now allowed.
        if (onCamera && !cameraStarted &&
            SetupHelper.isGranted(this, Manifest.permission.CAMERA)
        ) {
            startCamera()
        }
    }

    override fun onDestroy() {
        analyzerExecutor.shutdown()
        scanner.close()
        super.onDestroy()
    }

    /** Step 2: full-screen camera with white system icons; asks for the camera first if needed. */
    private fun showCamera() {
        onCamera = true
        PageSlide.swap(choosePage, cameraPage, forward = true)
        backToChoices.isEnabled = !cameraOnly
        setLightSystemBars(false)
        if (SetupHelper.isGranted(this, Manifest.permission.CAMERA)) {
            startCamera()
        } else {
            askedCamera = true
            cameraPermission.launch(Manifest.permission.CAMERA)
        }
    }

    /** Step 1: the choices. The camera is released so it never runs behind this page. */
    private fun showChoices() {
        onCamera = false
        stopCamera()
        PageSlide.swap(cameraPage, choosePage, forward = false)
        backToChoices.isEnabled = false
        setLightSystemBars(true)
    }

    private fun setLightSystemBars(light: Boolean) {
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = light
            isAppearanceLightNavigationBars = light
        }
    }

    /** No camera: say why and offer to allow it (the choices page still has photo / manual). */
    private fun showCameraNeeded() {
        findViewById<TextView>(R.id.hint).setText(R.string.qr_camera_needed)
        findViewById<View>(R.id.qr_hint_more).visibility = View.GONE
        findViewById<View>(R.id.qr_grant_camera).visibility = View.VISIBLE
        findViewById<View>(R.id.qr_zoom).visibility = View.GONE
    }

    private fun startCamera() {
        cameraStarted = true
        findViewById<TextView>(R.id.hint).setText(R.string.qr_aim_hint)
        findViewById<View>(R.id.qr_hint_more).visibility = View.VISIBLE
        findViewById<View>(R.id.qr_grant_camera).visibility = View.GONE
        findViewById<View>(R.id.qr_zoom).visibility = View.VISIBLE
        val previewView = findViewById<PreviewView>(R.id.preview_view)
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            // Left the camera page while the provider was loading.
            if (!cameraStarted) return@addListener
            val cameraProvider = providerFuture.get()
            provider = cameraProvider
            val preview = Preview.Builder().build().also {
                it.surfaceProvider = previewView.surfaceProvider
            }
            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
            analysis.setAnalyzer(analyzerExecutor) { proxy -> analyze(proxy) }
            try {
                cameraProvider.unbindAll()
                camera = cameraProvider.bindToLifecycle(
                    this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis,
                )
                highlightZoom(1f)
                findViewById<View>(R.id.qr_torch).visibility =
                    if (camera?.cameraInfo?.hasFlashUnit() == true) View.VISIBLE else View.INVISIBLE
            } catch (e: Exception) {
                LogBus.log("[qr] camera bind failed: ${e.message}")
                findViewById<TextView>(R.id.hint).setText(R.string.qr_camera_failed)
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun stopCamera() {
        cameraStarted = false
        provider?.unbindAll()
        camera = null
        torchOn = false
        findViewById<ImageButton>(R.id.qr_torch).apply {
            imageTintList = ColorStateList.valueOf(Color.WHITE)
            visibility = View.INVISIBLE
        }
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
                        Toast.makeText(this, R.string.qr_photo_no_qr, Toast.LENGTH_LONG).show()
                    }
                }
                .addOnFailureListener {
                    handled.set(false)
                    LogBus.log("[qr] photo decode failed: ${it.message}")
                    Toast.makeText(this, R.string.qr_photo_failed, Toast.LENGTH_LONG).show()
                }
        } catch (e: Exception) {
            handled.set(false)
            LogBus.log("[qr] photo open failed: ${e.message}")
            Toast.makeText(this, R.string.qr_photo_failed, Toast.LENGTH_LONG).show()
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
