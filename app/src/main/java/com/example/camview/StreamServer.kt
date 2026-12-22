package com.example.camview

import java.io.BufferedOutputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/**
 * เซิร์ฟเวอร์ HTTP เล็ก ๆ บนมือถือ (โหมดกล้อง)
 *  GET /live?k=PIN   -> สตรีม MJPEG (ภาพสด)
 *  GET /status?k=PIN -> {"photoId":N}
 *  GET /photo?k=PIN  -> รูปล่าสุด (JPEG ไฟล์เต็ม)
 *  GET /shoot?k=PIN  -> สั่งถ่ายรูป
 *
 * หมายเหตุ: เวอร์ชัน 1 ใช้ HTTP ธรรมดา ไม่ได้เข้ารหัส ป้องกันด้วย PIN เท่านั้น
 */
class StreamServer(
    private val port: Int,
    pinInit: String,
    private val onShootRequest: () -> Unit,
    private val onCommand: (String, Map<String, String>) -> Unit = { _, _ -> }
) {
    @Volatile private var running = false
    @Volatile var pin: String = pinInit
    @Volatile private var server: ServerSocket? = null
    private val clients = java.util.Collections.synchronizedSet(mutableSetOf<Socket>())
    private val pool = Executors.newCachedThreadPool()
    private val latestFrame = AtomicReference<ByteArray?>(null)
    private val latestPhoto = AtomicReference<Pair<Long, ByteArray>?>(null)

    @Volatile var photoId: Long = 0L
        private set

    fun start() {
        running = true
        pool.execute {
            try {
                val s = ServerSocket(port)
                server = s
                if (!running) {
                    s.close()
                    return@execute
                }
                while (running) {
                    val client = s.accept()
                    pool.execute { handle(client) }
                }
            } catch (e: Exception) {
                // ปิดเซิร์ฟเวอร์หรือพอร์ตถูกใช้อยู่
            }
        }
    }

    fun stop() {
        running = false
        try { server?.close() } catch (e: Exception) {}
        synchronized(clients) {
            for (c in clients) {
                try { c.close() } catch (e: Exception) {}
            }
        }
        pool.shutdownNow()
    }

    fun pushFrame(jpeg: ByteArray) {
        latestFrame.set(jpeg)
    }

    fun pushPhoto(jpeg: ByteArray) {
        val id = photoId + 1
        latestPhoto.set(Pair(id, jpeg))
        photoId = id
    }

    private fun handle(sock: Socket) {
        clients.add(sock)
        try {
            sock.soTimeout = 10_000
            val input = sock.getInputStream().bufferedReader(Charsets.ISO_8859_1)
            val requestLine = input.readLine() ?: return
            while (true) {
                val h = input.readLine() ?: break
                if (h.isEmpty()) break
            }
            val parts = requestLine.split(" ")
            val target = parts.getOrElse(1) { "/" }
            val path = target.substringBefore("?")
            val query = target.substringAfter("?", "")
            val params: Map<String, String> = query.split("&").mapNotNull {
                val kv = it.split("=", limit = 2)
                if (kv.size == 2) kv[0] to kv[1] else null
            }.toMap()
            val key = params["k"] ?: ""
            val out = BufferedOutputStream(sock.getOutputStream())

            val ok = MessageDigest.isEqual(key.toByteArray(), pin.toByteArray())
            if (!ok) {
                respond(out, 403, "text/plain", "forbidden".toByteArray())
                return
            }
            when (path) {
                "/status" -> respond(out, 200, "application/json", "{\"photoId\":$photoId}".toByteArray())
                "/photo" -> {
                    val p = latestPhoto.get()
                    if (p == null) respond(out, 404, "text/plain", "no photo".toByteArray())
                    else respond(out, 200, "image/jpeg", p.second, "X-Photo-Id: ${p.first}\r\n")
                }
                "/zoom", "/flash" -> {
                    onCommand(path, params)
                    respond(out, 200, "text/plain", "ok".toByteArray())
                }
                "/shoot" -> {
                    onShootRequest()
                    respond(out, 200, "text/plain", "ok".toByteArray())
                }
                "/live" -> streamLive(out, sock)
                else -> respond(out, 404, "text/plain", "not found".toByteArray())
            }
        } catch (e: Exception) {
            // ผู้ดูตัดการเชื่อมต่อ
        } finally {
            clients.remove(sock)
            try { sock.close() } catch (e: Exception) {}
        }
    }

    private fun respond(out: OutputStream, code: Int, type: String, body: ByteArray, extraHeaders: String = "") {
        val status = when (code) { 200 -> "OK"; 403 -> "Forbidden"; 404 -> "Not Found"; else -> "Error" }
        out.write(
            ("HTTP/1.1 $code $status\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\n" +
                "Cache-Control: no-store\r\n$extraHeaders" + "Connection: close\r\n\r\n").toByteArray()
        )
        out.write(body)
        out.flush()
    }

    private fun streamLive(out: OutputStream, sock: Socket) {
        sock.soTimeout = 0
        out.write(
            ("HTTP/1.1 200 OK\r\nContent-Type: multipart/x-mixed-replace; boundary=frame\r\n" +
                "Cache-Control: no-store\r\nConnection: close\r\n\r\n").toByteArray()
        )
        out.flush()
        var last: ByteArray? = null
        var lastSentMs = 0L
        while (running) {
            val f = latestFrame.get()
            val now = System.currentTimeMillis()
            // ส่งเฟรมซ้ำทุก 1 วินาทีถ้าไม่มีเฟรมใหม่ เพื่อไม่ให้การเชื่อมต่อหมดเวลา
            if (f != null && (f !== last || now - lastSentMs > 1000)) {
                out.write("--frame\r\nContent-Type: image/jpeg\r\nContent-Length: ${f.size}\r\n\r\n".toByteArray())
                out.write(f)
                out.write("\r\n".toByteArray())
                out.flush()
                last = f
                lastSentMs = now
            } else {
                Thread.sleep(10)
            }
        }
    }
}
