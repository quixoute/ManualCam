package com.sourav.manualcam

import android.content.ContentResolver
import android.content.ContentUris
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.net.Uri
import android.os.SystemClock
import android.provider.MediaStore
import android.view.Surface
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** What the web dashboard is allowed to do. Implemented by MainActivity. */
interface RemoteControl {
    /** Current camera settings + capabilities as JSON (called from server threads). */
    fun stateJson(): JSONObject

    /** Apply settings (iso, shutter, kelvin, awb, focus, fps, res, rec). Returns an error text or null. */
    fun apply(params: Map<String, String>): String?
}

/** Holds the newest JPEG frame and lets any number of HTTP clients wait for the next one. */
class FrameHub {
    private val lock = ReentrantLock()
    private val cond = lock.newCondition()
    private var jpeg: ByteArray? = null
    private var seq = 0L
    private val viewers = AtomicInteger(0)

    val viewerCount: Int get() = viewers.get()
    fun addViewer() { viewers.incrementAndGet() }
    fun removeViewer() { viewers.decrementAndGet() }

    fun publish(frame: ByteArray) = lock.withLock {
        jpeg = frame
        seq++
        cond.signalAll()
    }

    fun currentSeq(): Long = lock.withLock { seq }
    fun latest(): ByteArray? = lock.withLock { jpeg }

    /** Blocks until a frame newer than [lastSeq] exists. Returns null on timeout. */
    fun await(lastSeq: Long, timeoutMs: Long): Pair<Long, ByteArray>? = lock.withLock {
        var nanos = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (jpeg == null || seq == lastSeq) {
            if (nanos <= 0L) return@withLock null
            nanos = cond.awaitNanos(nanos)
        }
        Pair(seq, jpeg!!)
    }
}

/**
 * An extra Camera2 output (YUV ImageReader) that is turned into JPEG frames on its own thread.
 * Nothing is encoded while nobody is watching, so an idle stream costs almost nothing.
 */
class MjpegSource(val width: Int, val height: Int, private val hub: FrameHub) {
    /** Clockwise degrees (0/90/180/270) needed to make the raw sensor frame upright. */
    @Volatile var rotation = 0
    @Volatile var quality = 80
    @Volatile var maxFps = 30

    private val thread = HandlerThread("MjpegEncoder").also { it.start() }
    private val reader = ImageReader.newInstance(width, height, ImageFormat.YUV_420_888, 3)
    private val nv21 = ByteArray(width * height * 3 / 2)
    private val flipped = ByteArray(width * height * 3 / 2)
    private val bos = ByteArrayOutputStream(256 * 1024)
    private var lastEncodeMs = 0L
    @Volatile private var closed = false

    val surface: Surface get() = reader.surface

    init {
        reader.setOnImageAvailableListener({ r -> onImage(r) }, Handler(thread.looper))
    }

    private fun onImage(r: ImageReader) {
        val img: Image? = try { r.acquireLatestImage() } catch (e: Exception) { null }
        if (img == null) return
        try {
            val now = SystemClock.elapsedRealtime()
            if (closed || hub.viewerCount == 0 || now - lastEncodeMs < 1000L / maxFps) return
            lastEncodeMs = now
            toNv21(img, nv21)
            var src = nv21
            var ow = width
            var oh = height
            when (rotation) {
                180 -> { flip180(nv21, flipped, width, height); src = flipped }
                90, 270 -> {
                    rotate90(nv21, flipped, width, height, rotation == 90)
                    src = flipped
                    ow = height
                    oh = width
                }
            }
            bos.reset()
            YuvImage(src, ImageFormat.NV21, ow, oh, null)
                .compressToJpeg(Rect(0, 0, ow, oh), quality, bos)
            hub.publish(bos.toByteArray())
        } catch (e: Exception) {
            // reader closed mid-frame, or a bad frame: skip it
        } finally {
            try { img.close() } catch (e: Exception) {}
        }
    }

    fun close() {
        closed = true
        try { reader.setOnImageAvailableListener(null, null) } catch (e: Exception) {}
        try { reader.close() } catch (e: Exception) {}
        thread.quitSafely()
    }

    /** YUV_420_888 (any row/pixel stride) -> NV21. */
    private fun toNv21(img: Image, out: ByteArray) {
        val w = img.width
        val h = img.height
        val yP = img.planes[0]
        val uP = img.planes[1]
        val vP = img.planes[2]

        val yBuf = yP.buffer
        val yRow = yP.rowStride
        if (yRow == w && yP.pixelStride == 1) {
            yBuf.position(0)
            yBuf.get(out, 0, w * h)
        } else {
            for (r in 0 until h) {
                yBuf.position(r * yRow)
                yBuf.get(out, r * w, w)
            }
        }

        val uBuf = uP.buffer
        val vBuf = vP.buffer
        val uRow = uP.rowStride
        val uPix = uP.pixelStride
        val vRow = vP.rowStride
        val vPix = vP.pixelStride
        var o = w * h
        for (r in 0 until h / 2) {
            for (c in 0 until w / 2) {
                out[o++] = vBuf.get(r * vRow + c * vPix)
                out[o++] = uBuf.get(r * uRow + c * uPix)
            }
        }
    }

    /** Rotate an NV21 frame by 90 degrees (clockwise or counter-clockwise); the result is h wide, w tall. */
    private fun rotate90(src: ByteArray, dst: ByteArray, w: Int, h: Int, clockwise: Boolean) {
        val ySize = w * h
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val d = if (clockwise) x * h + (h - 1 - y) else (w - 1 - x) * h + y
                dst[d] = src[row + x]
            }
        }
        val hw = w / 2
        val hh = h / 2
        for (y in 0 until hh) {
            for (x in 0 until hw) {
                val s = ySize + (y * hw + x) * 2
                val d = ySize + (if (clockwise) x * hh + (hh - 1 - y) else (hw - 1 - x) * hh + y) * 2
                dst[d] = src[s]
                dst[d + 1] = src[s + 1]
            }
        }
    }

    /** Rotate an NV21 frame by 180 degrees. */
    private fun flip180(src: ByteArray, dst: ByteArray, w: Int, h: Int) {
        val ySize = w * h
        for (i in 0 until ySize) dst[i] = src[ySize - 1 - i]
        val uvSize = ySize / 2
        var i = 0
        while (i < uvSize) {
            dst[ySize + i] = src[ySize + uvSize - 2 - i]
            dst[ySize + i + 1] = src[ySize + uvSize - 1 - i]
            i += 2
        }
    }
}

/**
 * Minimal HTTP server (no dependencies):
 *   /                 dashboard page
 *   /video            MJPEG stream (multipart/x-mixed-replace) - works in browsers, VLC, OBS, ffmpeg
 *   /snapshot.jpg     one JPEG
 *   /api/state        camera state JSON
 *   /api/set?...      change settings
 * Every request needs ?key=<code shown on the phone>.
 */
class StreamServer(
    private val hub: FrameHub,
    private val remote: RemoteControl,
    private val dashboardHtml: ByteArray,
    private val key: String,
    private val resolver: ContentResolver
) {
    private var serverSocket: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool()
    private val sockets = CopyOnWriteArraySet<Socket>()
    @Volatile private var running = false
    var port = 0
        private set

    fun start(): Boolean {
        for (p in 8080..8089) {
            try {
                serverSocket = ServerSocket(p)
                port = p
                break
            } catch (e: IOException) {
            }
        }
        val ss = serverSocket ?: return false
        running = true
        pool.execute {
            while (running) {
                try {
                    val s = ss.accept()
                    pool.execute { handle(s) }
                } catch (e: Exception) {
                    if (!running) break
                }
            }
        }
        return true
    }

    fun stop() {
        running = false
        try { serverSocket?.close() } catch (e: Exception) {}
        serverSocket = null
        sockets.forEach { try { it.close() } catch (e: Exception) {} }
        sockets.clear()
        pool.shutdownNow()
    }

    private fun keyOk(k: String?): Boolean =
        k != null && MessageDigest.isEqual(k.toByteArray(), key.toByteArray())

    private fun parseQuery(q: String): Map<String, String> {
        if (q.isEmpty()) return emptyMap()
        val m = HashMap<String, String>()
        for (pair in q.split("&")) {
            if (pair.isEmpty()) continue
            val k = URLDecoder.decode(pair.substringBefore('='), "UTF-8")
            val v = URLDecoder.decode(pair.substringAfter('=', ""), "UTF-8")
            m[k] = v
        }
        return m
    }

    private fun handle(s: Socket) {
        sockets.add(s)
        try {
            s.soTimeout = 10_000
            s.tcpNoDelay = true
            val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.ISO_8859_1))
            val requestLine = reader.readLine() ?: return
            val headers = HashMap<String, String>()
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                val i = line.indexOf(':')
                if (i > 0) headers[line.substring(0, i).trim().lowercase()] = line.substring(i + 1).trim()
            }
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val target = parts[1]
            val path = target.substringBefore('?')
            val query = parseQuery(target.substringAfter('?', ""))
            val out = s.getOutputStream()

            if (path == "/favicon.ico") { respond(out, 204, "image/x-icon", ByteArray(0)); return }
            if (!keyOk(query["key"])) {
                respond(out, 403, "text/plain", "Forbidden: open the address shown on the phone (it includes ?key=...)".toByteArray())
                return
            }
            if (path.startsWith("/clip/")) {
                val id = path.removePrefix("/clip/").toLongOrNull()
                if (id == null) respond(out, 404, "text/plain", "Not found".toByteArray())
                else serveClip(s, out, id, query["dl"] == "1", headers["range"])
                return
            }
            when (path) {
                "/api/clips" -> respond(out, 200, "application/json", listClips().toString().toByteArray())
                "/", "/index.html" -> respond(out, 200, "text/html; charset=utf-8", dashboardHtml)
                "/video" -> streamMjpeg(s, out)
                "/snapshot.jpg" -> snapshot(out)
                "/api/state" -> respond(out, 200, "application/json", remote.stateJson().toString().toByteArray())
                "/api/set" -> {
                    val err = remote.apply(query)
                    val body = JSONObject().put("ok", err == null).put("error", err ?: "")
                    respond(out, if (err == null) 200 else 400, "application/json", body.toString().toByteArray())
                }
                else -> respond(out, 404, "text/plain", "Not found".toByteArray())
            }
        } catch (e: Exception) {
            // client went away
        } finally {
            sockets.remove(s)
            try { s.close() } catch (e: Exception) {}
        }
    }

    private fun respond(out: OutputStream, code: Int, type: String, body: ByteArray) {
        val reason = when (code) { 200 -> "OK"; 204 -> "No Content"; 400 -> "Bad Request"; 403 -> "Forbidden"; 416 -> "Range Not Satisfiable"; else -> "Not Found" }
        out.write(
            ("HTTP/1.1 $code $reason\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\n" +
                "Cache-Control: no-store\r\nConnection: close\r\n\r\n").toByteArray()
        )
        out.write(body)
        out.flush()
    }

    private fun streamMjpeg(s: Socket, out: OutputStream) {
        s.soTimeout = 0
        out.write(
            ("HTTP/1.1 200 OK\r\nContent-Type: multipart/x-mixed-replace; boundary=frame\r\n" +
                "Cache-Control: no-cache, no-store\r\nPragma: no-cache\r\nConnection: close\r\n\r\n").toByteArray()
        )
        hub.addViewer()
        try {
            var seq = -1L
            while (running && !s.isClosed) {
                val f = hub.await(seq, 3000) ?: continue
                seq = f.first
                val jpeg = f.second
                out.write("--frame\r\nContent-Type: image/jpeg\r\nContent-Length: ${jpeg.size}\r\n\r\n".toByteArray())
                out.write(jpeg)
                out.write("\r\n".toByteArray())
                out.flush()
            }
        } finally {
            hub.removeViewer()
        }
    }

    private fun snapshot(out: OutputStream) {
        hub.addViewer()                         // wakes the encoder for a moment
        try {
            val fresh = hub.await(hub.currentSeq(), 2000)?.second ?: hub.latest()
            if (fresh == null) respond(out, 404, "text/plain", "No frame yet".toByteArray())
            else respond(out, 200, "image/jpeg", fresh)
        } finally {
            hub.removeViewer()
        }
    }

    // ---------------------------------------------------------------------
    // Clips recorded by this app (Movies/ManualCam): list + download
    // ---------------------------------------------------------------------

    private class ClipInfo(val name: String, val size: Long)

    private fun listClips(): JSONArray {
        val arr = JSONArray()
        val v = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        val proj = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.DATE_ADDED,
            MediaStore.Video.Media.DURATION
        )
        val sel = MediaStore.Video.Media.RELATIVE_PATH + " LIKE ?"
        try {
            resolver.query(v, proj, sel, arrayOf("Movies/ManualCam%"), MediaStore.Video.Media.DATE_ADDED + " DESC")
                ?.use { c ->
                    while (c.moveToNext()) {
                        arr.put(
                            JSONObject()
                                .put("id", c.getLong(0))
                                .put("name", c.getString(1))
                                .put("size", c.getLong(2))
                                .put("added", c.getLong(3))
                                .put("durationMs", c.getLong(4))
                        )
                    }
                }
        } catch (e: Exception) {
            // no access / query failed: return what we have
        }
        return arr
    }

    private fun clipInfo(uri: Uri): ClipInfo? {
        val proj = arrayOf(
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.RELATIVE_PATH
        )
        resolver.query(uri, proj, null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val rel = c.getString(2) ?: ""
                if (rel.startsWith("Movies/ManualCam")) return ClipInfo(c.getString(0), c.getLong(1))
            }
        }
        return null
    }

    /** Streams one MP4 (with Range support so browsers can seek / resume). */
    private fun serveClip(s: Socket, out: OutputStream, id: Long, download: Boolean, range: String?) {
        val uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id)
        val info = try { clipInfo(uri) } catch (e: Exception) { null }
        if (info == null || info.size <= 0) {
            respond(out, 404, "text/plain", "Clip not found".toByteArray())
            return
        }
        var start = 0L
        var end = info.size - 1
        var partial = false
        if (range != null && range.startsWith("bytes=")) {
            val r = range.removePrefix("bytes=").substringBefore(',').split("-")
            val a = r.getOrNull(0)?.trim()?.toLongOrNull()
            val b = r.getOrNull(1)?.trim()?.toLongOrNull()
            if (a != null) { start = a; if (b != null) end = minOf(b, end) }
            else if (b != null) { start = maxOf(0L, info.size - b) }     // "bytes=-N" = last N bytes
            if (start > end || start >= info.size) {
                out.write(("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */${info.size}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").toByteArray())
                out.flush()
                return
            }
            partial = true
        }
        val length = end - start + 1
        val head = StringBuilder()
        head.append(if (partial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
        head.append("Content-Type: video/mp4\r\nAccept-Ranges: bytes\r\nContent-Length: $length\r\n")
        if (partial) head.append("Content-Range: bytes $start-$end/${info.size}\r\n")
        if (download) head.append("Content-Disposition: attachment; filename=\"${info.name}\"\r\n")
        head.append("Cache-Control: no-store\r\nConnection: close\r\n\r\n")

        s.soTimeout = 0
        resolver.openFileDescriptor(uri, "r")?.use { pfd ->
            FileInputStream(pfd.fileDescriptor).use { fin ->
                fin.channel.position(start)
                out.write(head.toString().toByteArray())
                val buf = ByteArray(64 * 1024)
                var left = length
                while (left > 0 && running && !s.isClosed) {
                    val n = fin.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    left -= n
                }
                out.flush()
            }
        } ?: respond(out, 404, "text/plain", "Clip not readable".toByteArray())
    }
}
