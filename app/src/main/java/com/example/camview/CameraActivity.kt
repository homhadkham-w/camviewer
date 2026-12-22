package com.example.camview

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.random.Random

/** โหมดกล้อง: ใช้บนมือถือ ถ่ายภาพ ส่งภาพสด และส่งรูปที่ถ่ายไปให้แท็บเล็ต */
class CameraActivity : AppCompatActivity() {

    private val port = 8080
    private lateinit var pin: String
    private lateinit var server: StreamServer
    private lateinit var previewView: PreviewView
    private lateinit var infoText: TextView
    private lateinit var analysisExecutor: ExecutorService
    private lateinit var captureExecutor: ExecutorService
    private var imageCapture: ImageCapture? = null
    private var imageAnalysis: ImageAnalysis? = null
    private var camera: androidx.camera.core.Camera? = null
    private var lastFrameMs = 0L

    private val displayListener = object : android.hardware.display.DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        @Suppress("DEPRECATION")
        override fun onDisplayChanged(displayId: Int) {
            val rotation = windowManager.defaultDisplay.rotation
            imageCapture?.targetRotation = rotation
            imageAnalysis?.targetRotation = rotation
        }
    }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startCamera()
            else {
                Toast.makeText(this, "ต้องอนุญาตกล้องก่อนใช้งาน", Toast.LENGTH_LONG).show()
                finish()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val prefs = getSharedPreferences("camview", MODE_PRIVATE)
        pin = prefs.getString("pin", null) ?: newPin().also { prefs.edit().putString("pin", it).apply() }
        analysisExecutor = Executors.newSingleThreadExecutor()
        captureExecutor = Executors.newSingleThreadExecutor()

        server = StreamServer(
            port, pin,
            { runOnUiThread { takePhoto() } },
            { path, params -> runOnUiThread { handleCommand(path, params) } }
        )

        val root = FrameLayout(this)
        previewView = PreviewView(this)
        root.addView(previewView, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)

        infoText = TextView(this).apply {
            setBackgroundColor(0x99000000.toInt())
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(24, 16, 24, 16)
            text = "IP: ${localAddresses()}\nPIN: $pin\nพอร์ต: $port"
        }
        root.addView(
            infoText,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START)
        )

        val shutter = Button(this).apply {
            text = "ถ่าย"
            setOnClickListener { takePhoto() }
        }
        val newPinBtn = Button(this).apply {
            text = "สร้าง PIN ใหม่"
            setOnClickListener {
                pin = newPin()
                getSharedPreferences("camview", MODE_PRIVATE).edit().putString("pin", pin).apply()
                server.pin = pin
                infoText.text = "IP: ${localAddresses()}\nPIN: $pin\nพอร์ต: $port"
            }
        }
        root.addView(
            newPinBtn,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END)
        )
        root.addView(
            shutter,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        )

        setContentView(root)
        server.start()
        (getSystemService(DISPLAY_SERVICE) as android.hardware.display.DisplayManager)
            .registerDisplayListener(displayListener, null)

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun startCamera() {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            val provider = providerFuture.get()

            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(previewView.surfaceProvider)
            }

            val capture = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                .build()
            imageCapture = capture

            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                .build()
            imageAnalysis = analysis
            analysis.setAnalyzer(analysisExecutor) { image ->
                try {
                    val now = System.currentTimeMillis()
                    if (now - lastFrameMs >= 66) { // ประมาณ 15 เฟรมต่อวินาที
                        lastFrameMs = now
                        val bmp = image.toBitmap()
                        val rotated = rotateAndScale(bmp, image.imageInfo.rotationDegrees)
                        val bos = ByteArrayOutputStream()
                        rotated.compress(Bitmap.CompressFormat.JPEG, 70, bos)
                        server.pushFrame(bos.toByteArray())
                    }
                } catch (e: Exception) {
                } finally {
                    image.close()
                }
            }

            try {
                provider.unbindAll()
                camera = provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, capture, analysis)
            } catch (e: Exception) {
                Toast.makeText(this, "เปิดกล้องไม่ได้: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun newPin(): String = String.format("%06d", Random.nextInt(0, 1_000_000))

    private fun handleCommand(path: String, params: Map<String, String>) {
        when (path) {
            "/zoom" -> {
                val cam = camera ?: return
                val ratio = params["v"]?.toFloatOrNull() ?: return
                val zs = cam.cameraInfo.zoomState.value ?: return
                cam.cameraControl.setZoomRatio(ratio.coerceIn(zs.minZoomRatio, zs.maxZoomRatio))
            }
            "/flash" -> {
                imageCapture?.flashMode =
                    if (params["on"] == "1") ImageCapture.FLASH_MODE_ON else ImageCapture.FLASH_MODE_OFF
            }
        }
    }

    // หน้าจอหมุนแล้วไม่สร้างกิจกรรมใหม่ (กัน PIN และเซิร์ฟเวอร์รีเซ็ต) จึงอัปเดตทิศทางกล้องเอง
    @Suppress("DEPRECATION")
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        val rotation = windowManager.defaultDisplay.rotation
        imageCapture?.targetRotation = rotation
        imageAnalysis?.targetRotation = rotation
    }

    private fun rotateAndScale(src: Bitmap, degrees: Int): Bitmap {
        val maxSide = 960f
        val scale = minOf(1f, maxSide / maxOf(src.width, src.height))
        val m = Matrix()
        m.postRotate(degrees.toFloat())
        if (scale < 1f) m.postScale(scale, scale)
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
    }

    private fun takePhoto() {
        val capture = imageCapture ?: return
        val file = File(cacheDir, "shot_${System.currentTimeMillis()}.jpg")
        val options = ImageCapture.OutputFileOptions.Builder(file).build()
        capture.takePicture(options, captureExecutor, object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(result: ImageCapture.OutputFileResults) {
                try {
                    server.pushPhoto(file.readBytes())
                } catch (e: Exception) {
                    runOnUiThread {
                        Toast.makeText(this@CameraActivity, "ส่งรูปไม่สำเร็จ", Toast.LENGTH_SHORT).show()
                    }
                } finally {
                    file.delete()
                }
            }

            override fun onError(exception: ImageCaptureException) {
                runOnUiThread {
                    Toast.makeText(this@CameraActivity, "ถ่ายไม่สำเร็จ: ${exception.message}", Toast.LENGTH_SHORT).show()
                }
            }
        })
    }

    private fun localAddresses(): String {
        val list = mutableListOf<String>()
        try {
            for (ni in NetworkInterface.getNetworkInterfaces()) {
                if (!ni.isUp || ni.isLoopback) continue
                for (addr in ni.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        list.add("${addr.hostAddress} (${ni.name})")
                    }
                }
            }
        } catch (e: Exception) {}
        return if (list.isEmpty()) "ไม่พบ (เปิดฮอตสปอตหรือต่อ Wi-Fi)" else list.joinToString(", ")
    }

    override fun onDestroy() {
        super.onDestroy()
        (getSystemService(DISPLAY_SERVICE) as android.hardware.display.DisplayManager)
            .unregisterDisplayListener(displayListener)
        server.stop()
        analysisExecutor.shutdown()
        captureExecutor.shutdown()
    }
}
