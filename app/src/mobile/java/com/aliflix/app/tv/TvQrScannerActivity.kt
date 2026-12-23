package com.aliflix.app.tv

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.zxing.BarcodeFormat
import com.journeyapps.barcodescanner.BarcodeCallback
import com.journeyapps.barcodescanner.BarcodeResult
import com.journeyapps.barcodescanner.DecoratedBarcodeView
import com.journeyapps.barcodescanner.DefaultDecoderFactory
import kotlin.math.roundToInt

/** Minimal QR scanner tuned for bright TV screens across a room: continuous AF, zoom pills, and anti-glare EV. */
class TvQrScannerActivity : ComponentActivity() {
    companion object {
        const val EXTRA_QR_RESULT = "aliflix.tv.QR_RESULT"
    }

    private lateinit var barcodeView: DecoratedBarcodeView
    private var zoomLevel = 1f
    private var antiGlare = true
    private var handled = false
    private val zoomButtons = mutableListOf<Pair<Float, TextView>>()
    private var glareButton: TextView? = null

    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startScanning() else {
            setResult(Activity.RESULT_CANCELED)
            finish()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        barcodeView = DecoratedBarcodeView(this).apply {
            statusView.visibility = View.GONE
            barcodeView.decoderFactory = DefaultDecoderFactory(listOf(BarcodeFormat.QR_CODE))
            barcodeView.cameraSettings.isAutoFocusEnabled = true
            barcodeView.cameraSettings.isContinuousFocusEnabled = true
            barcodeView.cameraSettings.isExposureEnabled = true
        }
        root.addView(barcodeView, FrameLayout.LayoutParams(-1, -1))

        val scaleDetector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    val next = (zoomLevel * detector.scaleFactor).coerceIn(1f, 4f)
                    if (next != zoomLevel) {
                        zoomLevel = next
                        applyCameraTuning()
                        updateControlStyles()
                    }
                    return true
                }
            },
        )
        barcodeView.setOnTouchListener { _, event ->
            scaleDetector.onTouchEvent(event)
            true
        }

        val topBar = FrameLayout(this).apply {
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        val close = ImageButton(this).apply {
            setImageResource(android.R.drawable.ic_menu_close_clear_cancel)
            setColorFilter(Color.WHITE)
            background = pillDrawable(Color.argb(150, 14, 14, 22), Color.argb(60, 255, 255, 255))
            contentDescription = "Close"
            setOnClickListener {
                setResult(Activity.RESULT_CANCELED)
                finish()
            }
        }
        topBar.addView(close, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.START or Gravity.CENTER_VERTICAL))

        val glare = TextView(this).apply {
            text = "Anti-glare"
            textSize = 13f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setOnClickListener {
                antiGlare = !antiGlare
                applyCameraTuning()
                updateControlStyles()
            }
        }
        glareButton = glare
        topBar.addView(glare, FrameLayout.LayoutParams(-2, -2, Gravity.END or Gravity.CENTER_VERTICAL))
        root.addView(topBar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        val zoomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = pillDrawable(Color.argb(155, 14, 14, 22), Color.argb(40, 255, 255, 255))
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }
        listOf(1f to "1x", 2f to "2x", 3f to "3x").forEach { (factor, label) ->
            val pill = TextView(this).apply {
                text = label
                textSize = 14f
                gravity = Gravity.CENTER
                minWidth = dp(56)
                setPadding(dp(14), dp(10), dp(14), dp(10))
                setOnClickListener {
                    zoomLevel = factor
                    applyCameraTuning()
                    updateControlStyles()
                }
            }
            zoomButtons += factor to pill
            zoomBar.addView(pill, LinearLayout.LayoutParams(-2, -2).apply {
                marginStart = dp(3)
                marginEnd = dp(3)
            })
        }
        root.addView(
            zoomBar,
            FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                bottomMargin = dp(36)
            },
        )
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            topBar.setPadding(dp(16), bars.top + dp(12), dp(16), dp(12))
            (zoomBar.layoutParams as FrameLayout.LayoutParams).bottomMargin = bars.bottom + dp(28)
            zoomBar.requestLayout()
            insets
        }
        updateControlStyles()
        setContentView(root)

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startScanning()
        } else {
            cameraPermission.launch(Manifest.permission.CAMERA)
        }
    }

    private fun startScanning() {
        barcodeView.decodeSingle(object : BarcodeCallback {
            override fun barcodeResult(result: BarcodeResult) {
                if (handled) return
                val text = result.text?.trim().orEmpty()
                if (text.isEmpty()) return
                handled = true
                setResult(Activity.RESULT_OK, Intent().putExtra(EXTRA_QR_RESULT, text))
                finish()
            }
        })
        barcodeView.resume()
        barcodeView.postDelayed({ applyCameraTuning() }, 350L)
    }

    @Suppress("DEPRECATION")
    private fun applyCameraTuning() {
        val instance = barcodeView.barcodeView.cameraInstance ?: return
        runCatching {
            instance.changeCameraParameters { params ->
                if (params.supportedFocusModes?.contains(android.hardware.Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE) == true) {
                    params.focusMode = android.hardware.Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE
                }
                if (params.minExposureCompensation < 0) {
                    params.exposureCompensation = if (antiGlare) {
                        maxOf(params.minExposureCompensation, -2)
                    } else 0
                }
                if (params.isZoomSupported && params.maxZoom > 0) {
                    val targetRatio = (zoomLevel * 100f).roundToInt()
                    val ratios = params.zoomRatios
                    val index = if (!ratios.isNullOrEmpty()) {
                        ratios.indices.minByOrNull { kotlin.math.abs(ratios[it] - targetRatio) } ?: 0
                    } else {
                        ((zoomLevel - 1f) / 3f * params.maxZoom).roundToInt()
                    }
                    params.zoom = index.coerceIn(0, params.maxZoom)
                }
                params
            }
        }
    }

    private fun updateControlStyles() {
        zoomButtons.forEach { (factor, view) ->
            val selected = kotlin.math.abs(zoomLevel - factor) < 0.35f
            view.setTextColor(if (selected) Color.BLACK else Color.WHITE)
            view.background = pillDrawable(
                if (selected) Color.rgb(206, 194, 255) else Color.TRANSPARENT,
                Color.TRANSPARENT,
            )
        }
        glareButton?.apply {
            setTextColor(if (antiGlare) Color.BLACK else Color.WHITE)
            background = pillDrawable(
                if (antiGlare) Color.rgb(206, 194, 255) else Color.argb(150, 14, 14, 22),
                Color.argb(if (antiGlare) 0 else 60, 255, 255, 255),
            )
        }
    }

    private fun pillDrawable(fill: Int, stroke: Int) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(24).toFloat()
        if (stroke != Color.TRANSPARENT) setStroke(dp(1), stroke)
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    override fun onResume() {
        super.onResume()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            barcodeView.resume()
            barcodeView.postDelayed({ applyCameraTuning() }, 350L)
        }
    }

    override fun onPause() {
        barcodeView.pause()
        super.onPause()
    }
}
