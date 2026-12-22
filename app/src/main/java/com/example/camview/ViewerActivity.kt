package com.example.camview

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/** โหมดจอ: ใช้บนแท็บเล็ต แสดงภาพสดและรูปที่ถ่าย พร้อมโหมดค้างรูป */
class ViewerActivity : AppCompatActivity() {

    private enum class HoldMode { NONE, TIMER, FOREVER }

    private lateinit var base: String
    private lateinit var pin: String
    private lateinit var liveView: ImageView
    private lateinit var photoView: ImageView
    private lateinit var statusText: TextView
    private lateinit var secondsInput: EditText
    private val ui = Handler(Looper.getMainLooper())
    @Volatile private var running = true
    @Volatile private var liveConn: HttpURLConnection? = null
    @Volatile private var mode = HoldMode.TIMER
    private var hideRunnable: Runnable? = null
    private var lastPhotoId = -1L
    @Volatile private var userRotation = 0
    private var fillMode = false
    private var zoom = 1f
    private var lastZoomSentMs = 0L
    private var flashOn = false
    private var lastPhotoBmp: Bitmap? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        base = "http://${intent.getStringExtra("ip")}:8080"
        pin = intent.getStringExtra("pin") ?: ""

        val root = FrameLayout(this).apply { setBackgroundColor(0xFF000000.toInt()) }

        liveView = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        root.addView(liveView, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)

        // บีบนิ้วบนภาพสดเพื่อซูมกล้องบนมือถือ
        val scaleDetector = android.view.ScaleGestureDetector(this, object : android.view.ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: android.view.ScaleGestureDetector): Boolean {
                zoom = (zoom * d.scaleFactor).coerceIn(1f, 10f)
                val now = System.currentTimeMillis()
                if (now - lastZoomSentMs > 100) {
                    lastZoomSentMs = now
                    sendCommand("/zoom", "&v=$zoom")
                }
                return true
            }

            override fun onScaleEnd(d: android.view.ScaleGestureDetector) {
                sendCommand("/zoom", "&v=$zoom")
            }
        })
        liveView.setOnTouchListener { _, ev ->
            scaleDetector.onTouchEvent(ev)
            true
        }

        photoView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(0xFF000000.toInt())
            visibility = View.GONE
            setOnClickListener { hidePhoto() } // แตะเพื่อกลับไปภาพสด
        }
        root.addView(photoView, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)

        statusText = TextView(this).apply {
            setTextColor(0xFFFFFFFF.toInt())
            setBackgroundColor(0x99000000.toInt())
            setPadding(24, 12, 24, 12)
            text = "กำลังเชื่อมต่อ..."
        }
        root.addView(
            statusText,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START)
        )

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0x99000000.toInt())
            setPadding(24, 12, 24, 12)
        }
        val spinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@ViewerActivity,
                android.R.layout.simple_spinner_dropdown_item,
                listOf("ไม่ค้าง", "ตั้งเวลา", "ค้างตลอด")
            )
            setSelection(1)
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                    mode = HoldMode.values()[pos]
                    when (mode) {
                        HoldMode.NONE -> hidePhoto()
                        HoldMode.FOREVER -> {
                            hideRunnable?.let { ui.removeCallbacks(it) }
                            hideRunnable = null
                        }
                        HoldMode.TIMER -> if (photoView.visibility == View.VISIBLE) scheduleHide()
                    }
                }
                override fun onNothingSelected(p: AdapterView<*>?) {}
            }
        }
        secondsInput = EditText(this).apply {
            setText("3")
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setTextColor(0xFFFFFFFF.toInt())
            minEms = 2
        }
        val shutter = Button(this).apply {
            text = "ถ่าย"
            setOnClickListener { requestShoot() }
        }
        val rotateBtn = Button(this).apply {
            text = "หมุน"
            setOnClickListener {
                userRotation = (userRotation + 90) % 360
                val b = lastPhotoBmp
                if (b != null && photoView.visibility == View.VISIBLE) photoView.setImageBitmap(rotated(b))
            }
        }
        val fillBtn = Button(this).apply {
            text = "เติมจอ"
            setOnClickListener {
                fillMode = !fillMode
                val t = if (fillMode) ImageView.ScaleType.CENTER_CROP else ImageView.ScaleType.FIT_CENTER
                liveView.scaleType = t
                photoView.scaleType = t
                text = if (fillMode) "พอดีจอ" else "เติมจอ"
            }
        }
        val flashBtn = Button(this).apply {
            text = "แฟลช: ปิด"
            setOnClickListener {
                flashOn = !flashOn
                sendCommand("/flash", "&on=${if (flashOn) 1 else 0}")
                text = if (flashOn) "แฟลช: เปิด" else "แฟลช: ปิด"
            }
        }
        bar.addView(spinner)
        bar.addView(TextView(this).apply { text = " วินาที:"; setTextColor(0xFFFFFFFF.toInt()) })
        bar.addView(secondsInput)
        bar.addView(rotateBtn)
        bar.addView(fillBtn)
        bar.addView(flashBtn)
        bar.addView(shutter)
        root.addView(
            bar,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        )

        setContentView(root)

        Thread { liveLoop() }.start()
        Thread { statusLoop() }.start()
    }

    // ---------- ภาพสด (MJPEG) ----------

    private fun liveLoop() {
        while (running) {
            var conn: HttpURLConnection? = null
            try {
                conn = open("/live")
                liveConn = conn
                conn.connectTimeout = 4000
                conn.readTimeout = 8000
                if (conn.responseCode != 200) throw RuntimeException("HTTP ${conn.responseCode}")
                setStatus("เชื่อมต่อแล้ว")
                val input = conn.inputStream.buffered()
                while (running) {
                    val len = readFrameLength(input)
                    val data = ByteArray(len)
                    readFully(input, data)
                    val bmp = BitmapFactory.decodeByteArray(data, 0, len)
                    if (bmp != null) {
                        val shown = rotated(bmp)
                        ui.post { liveView.setImageBitmap(shown) }
                    }
                }
            } catch (e: Exception) {
                setStatus("หลุดการเชื่อมต่อ กำลังต่อใหม่...")
            } finally {
                try { conn?.disconnect() } catch (e: Exception) {}
            }
            if (running) Thread.sleep(1000)
        }
    }

    /** อ่านหัวของแต่ละเฟรมจนเจอ Content-Length แล้วคืนความยาว */
    private fun readFrameLength(input: InputStream): Int {
        var len = -1
        while (true) {
            val line = readLine(input)
            if (line.startsWith("Content-Length:", ignoreCase = true)) {
                len = line.substringAfter(":").trim().toInt()
            }
            if (line.isEmpty() && len >= 0) return len
        }
    }

    private fun readLine(input: InputStream): String {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) throw java.io.EOFException()
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
        }
        return sb.toString()
    }

    private fun readFully(input: InputStream, buf: ByteArray) {
        var off = 0
        while (off < buf.size) {
            val n = input.read(buf, off, buf.size - off)
            if (n < 0) throw java.io.EOFException()
            off += n
        }
    }

    // ---------- รูปที่ถ่าย ----------

    private fun statusLoop() {
        while (running) {
            try {
                val conn = open("/status")
                conn.connectTimeout = 3000
                conn.readTimeout = 3000
                val body = conn.inputStream.bufferedReader().readText()
                conn.disconnect()
                val id = Regex("\"photoId\"\\s*:\\s*(\\d+)").find(body)?.groupValues?.get(1)?.toLong()
                if (id != null) {
                    if (lastPhotoId < 0 || id < lastPhotoId) {
                        lastPhotoId = id // รูปเก่าก่อนเริ่มดู หรือกล้องเริ่มนับใหม่ ไม่แสดง
                    } else if (id > lastPhotoId) {
                        // ตั้งค่าเลขรูปเมื่อรับรูปสำเร็จเท่านั้น ถ้าพลาดจะลองใหม่รอบหน้า
                        val got = fetchPhoto()
                        if (got >= 0) lastPhotoId = maxOf(id, got)
                    }
                }
            } catch (e: Exception) {
            }
            Thread.sleep(250)
        }
    }

    /** คืนเลขรูปที่ได้รับ (0 ถ้าเซิร์ฟเวอร์ไม่ส่งเลข) หรือ -1 เมื่อดึงรูปไม่สำเร็จและควรลองใหม่ */
    private fun fetchPhoto(): Long {
        var photoId = 0L
        val bytes: ByteArray = try {
            val conn = open("/photo")
            conn.connectTimeout = 5000
            conn.readTimeout = 15000
            photoId = conn.getHeaderField("X-Photo-Id")?.toLongOrNull() ?: 0L
            val data = conn.inputStream.readBytes()
            conn.disconnect()
            data
        } catch (e: Exception) {
            return -1L
        }
        try {
            val bmp = decodeWithExif(bytes)
            if (bmp != null) ui.post { showPhoto(bmp) }
        } catch (e: OutOfMemoryError) {
            setStatus("หน่วยความจำไม่พอสำหรับรูปนี้")
        } catch (e: Exception) {
        }
        saveCopy(bytes)
        return photoId
    }

    private fun saveCopy(bytes: ByteArray) {
        try {
            val dir = getExternalFilesDir("Pictures") ?: return
            File(dir, "IMG_${System.currentTimeMillis()}.jpg").writeBytes(bytes)
        } catch (e: Exception) {
        }
    }

    private fun decodeWithExif(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 3072) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
        val orientation = try {
            ExifInterface(ByteArrayInputStream(bytes))
                .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        } catch (e: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }
        val m = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { m.postRotate(90f); m.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_TRANSVERSE -> { m.postRotate(270f); m.postScale(-1f, 1f) }
            else -> return bmp
        }
        return Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
    }

    private fun showPhoto(bmp: Bitmap) {
        lastPhotoBmp = bmp
        hideRunnable?.let { ui.removeCallbacks(it) }
        hideRunnable = null
        when (mode) {
            HoldMode.NONE -> return
            HoldMode.TIMER -> {
                photoView.setImageBitmap(rotated(bmp))
                photoView.visibility = View.VISIBLE
                scheduleHide()
            }
            HoldMode.FOREVER -> {
                photoView.setImageBitmap(rotated(bmp))
                photoView.visibility = View.VISIBLE
            }
        }
    }

    private fun scheduleHide() {
        hideRunnable?.let { ui.removeCallbacks(it) }
        val secs = secondsInput.text.toString().toLongOrNull()?.coerceIn(1L, 600L) ?: 3L
        val r = Runnable { hidePhoto() }
        hideRunnable = r
        ui.postDelayed(r, secs * 1000)
    }

    private fun hidePhoto() {
        hideRunnable?.let { ui.removeCallbacks(it) }
        hideRunnable = null
        photoView.visibility = View.GONE
    }

    private fun requestShoot() {
        Thread {
            try {
                val conn = open("/shoot")
                conn.connectTimeout = 3000
                conn.readTimeout = 3000
                conn.inputStream.readBytes()
                conn.disconnect()
            } catch (e: Exception) {
                setStatus("สั่งถ่ายไม่สำเร็จ")
            }
        }.start()
    }

    // ---------- ตัวช่วย ----------

    private fun open(path: String, extra: String = ""): HttpURLConnection =
        URL("$base$path?k=$pin$extra").openConnection() as HttpURLConnection

    private fun sendCommand(path: String, extra: String) {
        Thread {
            try {
                val conn = open(path, extra)
                conn.connectTimeout = 3000
                conn.readTimeout = 3000
                conn.inputStream.readBytes()
                conn.disconnect()
            } catch (e: Exception) {
            }
        }.start()
    }

    private fun rotated(bmp: Bitmap): Bitmap {
        val d = userRotation
        if (d == 0) return bmp
        val m = Matrix().apply { postRotate(d.toFloat()) }
        return Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
    }

    private fun setStatus(s: String) {
        ui.post { statusText.text = s }
    }

    override fun onDestroy() {
        super.onDestroy()
        running = false
        ui.removeCallbacksAndMessages(null)
        Thread { try { liveConn?.disconnect() } catch (e: Exception) {} }.start()
    }
}
