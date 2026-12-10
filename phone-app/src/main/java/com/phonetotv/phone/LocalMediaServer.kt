package com.phonetotv.phone

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Environment
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.Locale
import java.util.concurrent.Executors

class LocalMediaServer(private val context: Context) {

    private val rootDir: File = Environment.getExternalStorageDirectory().canonicalFile
    private val pool = Executors.newCachedThreadPool()
    private var serverSocket: ServerSocket? = null
    @Volatile
    private var running = false

    private val tvUiHtmlBytes: ByteArray by lazy {
        context.assets.open("tv_ui.html").use { it.readBytes() }
    }

    fun start() {
        if (running) return
        running = true
        pool.execute {
            try {
                serverSocket = ServerSocket(PORT)
                while (running) {
                    val client = serverSocket?.accept() ?: break
                    pool.execute { handleClient(client) }
                }
            } catch (_: Exception) {
            }
        }
    }

    fun stop() {
        running = false
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            try {
                s.tcpNoDelay = true
                s.sendBufferSize = 512 * 1024
                val reader = BufferedReader(InputStreamReader(BufferedInputStream(s.getInputStream())))
                val requestLine = reader.readLine() ?: return
                val parts = requestLine.split(" ")
                if (parts.size < 2) return
                val method = parts[0].uppercase(Locale.US)
                val rawTarget = parts[1]

                val headers = mutableMapOf<String, String>()
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    val idx = line.indexOf(':')
                    if (idx > 0) {
                        headers[line.substring(0, idx).trim().lowercase(Locale.US)] =
                            line.substring(idx + 1).trim()
                    }
                }

                val qIdx = rawTarget.indexOf('?')
                val path = if (qIdx >= 0) rawTarget.substring(0, qIdx) else rawTarget
                val query = if (qIdx >= 0) rawTarget.substring(qIdx + 1) else ""
                val out = BufferedOutputStream(s.getOutputStream(), 256 * 1024)

                when {
                    path == "/" || path == "/index.html" -> serveHtml(out)
                    path == "/cast" -> serveCastHtml(out)
                    path == "/api/cast/status" -> serveCastStatus(out)
                    path == "/screen.mjpeg" -> serveScreenMjpeg(out)
                    path == "/screen.jpg" -> serveScreenJpg(out)
                    path == "/api/shortcuts" -> serveJson(out, buildShortcutsJson())
                    path == "/api/list" -> serveList(out, parseQueryParam(query, "path"))
                    path.startsWith("/thumb/") -> serveThumb(out, path.removePrefix("/thumb/"))
                    path.startsWith("/media/") -> serveMedia(out, path.removePrefix("/media/"), headers["range"], method == "HEAD")
                    else -> sendText(out, 404, "Not Found")
                }
            } catch (_: Exception) {
            }
        }
    }


    private fun serveCastStatus(out: OutputStream) {
        val json = JSONObject()
            .put("active", ScreenCastHolder.isCasting)
            .put("hasFrame", ScreenCastHolder.latestJpeg != null)
            .put("width", ScreenCastHolder.frameWidth)
            .put("height", ScreenCastHolder.frameHeight)
            .put("seq", ScreenCastHolder.frameSeq)
            .toString()
        serveJson(out, json)
    }

    private fun serveScreenJpg(out: OutputStream) {
        val jpg = ScreenCastHolder.latestJpeg
        if (!ScreenCastHolder.isCasting || jpg == null) {
            sendText(out, 204, "No Content")
            return
        }
        val header = "HTTP/1.1 200 OK\r\nContent-Type: image/jpeg\r\nContent-Length: ${jpg.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.UTF_8))
        out.write(jpg)
        out.flush()
    }

    private fun serveScreenMjpeg(out: OutputStream) {
        val boundary = "phonetotvframe"
        val header = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: multipart/x-mixed-replace; boundary=$boundary\r\n" +
            "Cache-Control: no-store, no-cache, must-revalidate\r\n" +
            "Pragma: no-cache\r\n" +
            "Connection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.UTF_8))
        out.flush()

        var lastSentSeq = -1L
        while (running && ScreenCastHolder.isCasting) {
            val currentSeq = ScreenCastHolder.frameSeq
            if (currentSeq == lastSentSeq) {
                synchronized(ScreenCastHolder.frameLock) {
                    try {
                        ScreenCastHolder.frameLock.wait(400)
                    } catch (_: InterruptedException) {
                        return
                    }
                }
            }
            if (!running || !ScreenCastHolder.isCasting) break
            val jpg = ScreenCastHolder.latestJpeg ?: continue
            lastSentSeq = ScreenCastHolder.frameSeq
            try {
                val partHeader = "--$boundary\r\nContent-Type: image/jpeg\r\nContent-Length: ${jpg.size}\r\n\r\n"
                out.write(partHeader.toByteArray(Charsets.UTF_8))
                out.write(jpg)
                out.write("\r\n".toByteArray(Charsets.UTF_8))
                out.flush()
            } catch (_: Exception) {
                break
            }
        }
    }

    private fun serveCastHtml(out: OutputStream) {
        val html = """<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0">
<title>Live Phone Cast</title>
<style>
  * { box-sizing: border-box; margin: 0; padding: 0; }
  html, body {
    width: 100%; height: 100%; background: #000; color: #f8fafc;
    font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
    overflow: hidden;
  }
  #stage {
    position: fixed; inset: 0; display: none; align-items: center; justify-content: center; background: #000;
  }
  #stage.live { display: flex; }
  #castImg {
    width: 100vw; height: 100vh; object-fit: contain; background: #000; display: block;
  }
  #waitWrap {
    position: fixed; inset: 0; display: flex; align-items: center; justify-content: center;
    background: linear-gradient(135deg, #070b14 0%, #0f172a 60%, #09182d 100%);
    padding: 32px;
  }
  #waitWrap.hidden { display: none; }
  .card {
    max-width: 680px; width: 100%; background: rgba(19, 28, 46, 0.94);
    border: 2px solid #25344f; border-radius: 22px; padding: 36px; text-align: left;
  }
  .pill {
    display: inline-block; background: rgba(52, 211, 153, 0.16); color: #34d399;
    padding: 5px 12px; border-radius: 999px; font-size: 0.82rem; font-weight: 800; letter-spacing: 0.04em;
  }
  h1 { font-size: 1.9rem; margin-top: 14px; font-weight: 800; }
  p { color: #94a3b8; margin-top: 10px; font-size: 1.05rem; line-height: 1.5; }
  .steps { margin-top: 22px; display: flex; flex-direction: column; gap: 12px; }
  .step {
    background: #0d1526; border: 1px solid #25344f; border-radius: 14px; padding: 14px 18px;
    font-size: 1.05rem; color: #e2e8f0;
  }
  .step b { color: #34d399; }
  .actions { margin-top: 26px; display: flex; gap: 14px; flex-wrap: wrap; }
  .btn {
    background: #131c2e; color: #f8fafc; border: 3px solid #25344f; border-radius: 12px;
    padding: 12px 22px; font-size: 1rem; font-weight: 700; cursor: pointer;
  }
  .btn:focus, .btn:hover {
    outline: none; background: #facc15; color: #070b14; border-color: #ffffff;
    transform: scale(1.05);
  }
</style>
</head>
<body>
  <div id="stage">
    <img id="castImg" alt="Live Phone Screen">
  </div>
  <div id="waitWrap">
    <div class="card">
      <span class="pill">SAME WI-FI &bull; ZERO TV LOGIN</span>
      <h1>Google Photos &mdash; Live Phone Cast</h1>
      <p>Ready to display your phone screen directly inside this TV app.</p>
      <div class="steps">
        <div class="step"><b>1.</b> On your phone, open <b>Phone Media Server</b>.</div>
        <div class="step"><b>2.</b> Tap <b>Cast Screen to TV (Google Photos)</b> &rarr; Tap <b>Start now</b>.</div>
        <div class="step"><b>3.</b> Google Photos will open on your phone and appear live here automatically!</div>
      </div>
      <div class="actions">
        <button class="btn" id="backBtn" onclick="window.location.href='/'">Back to Phone Storage</button>
      </div>
    </div>
  </div>
<script>
  const stage = document.getElementById('stage');
  const waitWrap = document.getElementById('waitWrap');
  const castImg = document.getElementById('castImg');
  let isLive = false;

  function startStream() {
    if (isLive) return;
    isLive = true;
    waitWrap.classList.add('hidden');
    stage.classList.add('live');
    castImg.src = '/screen.mjpeg?t=' + Date.now();
  }

  function stopStream() {
    if (!isLive) return;
    isLive = false;
    castImg.src = '';
    stage.classList.remove('live');
    waitWrap.classList.remove('hidden');
    document.getElementById('backBtn').focus();
  }

  castImg.onerror = () => {
    if (isLive) {
      setTimeout(() => { if (isLive) castImg.src = '/screen.mjpeg?t=' + Date.now(); }, 700);
    }
  };

  async function pollStatus() {
    try {
      const r = await fetch('/api/cast/status', { cache: 'no-store' });
      const d = await r.json();
      if (d.active) startStream();
      else stopStream();
    } catch (_) {}
  }

  document.getElementById('backBtn').focus();
  pollStatus();
  setInterval(pollStatus, 1000);
</script>
</body>
</html>"""
        val bytes = html.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.UTF_8))
        out.write(bytes)
        out.flush()
    }

    private fun serveHtml(out: OutputStream) {
        val bytes = tvUiHtmlBytes
        val header = "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.UTF_8))
        out.write(bytes)
        out.flush()
    }

    private fun serveJson(out: OutputStream, json: String, status: Int = 200) {
        val bytes = json.toByteArray(Charsets.UTF_8)
        val statusText = if (status == 200) "OK" else "Error"
        val header = "HTTP/1.1 $status $statusText\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.UTF_8))
        out.write(bytes)
        out.flush()
    }

    private fun sendText(out: OutputStream, status: Int, msg: String) {
        val bytes = msg.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 $status $msg\r\nContent-Type: text/plain\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.UTF_8))
        out.write(bytes)
        out.flush()
    }

    private fun safeResolve(relPath: String): File? {
        return try {
            val decoded = URLDecoder.decode(relPath, "UTF-8").trimStart('/')
            val target = File(rootDir, decoded).canonicalFile
            if (target == rootDir || target.path.startsWith(rootDir.path + File.separator)) target else null
        } catch (_: Exception) {
            null
        }
    }

    private fun serveThumb(out: OutputStream, rel: String) {
        val file = safeResolve(rel)
        if (file == null || !file.isFile) {
            sendText(out, 404, "Not Found")
            return
        }
        try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            var sample = 1
            while (bounds.outWidth / sample > 360 || bounds.outHeight / sample > 360) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            val bmp = BitmapFactory.decodeFile(file.absolutePath, opts)
            if (bmp != null) {
                val baos = ByteArrayOutputStream()
                bmp.compress(Bitmap.CompressFormat.JPEG, 75, baos)
                bmp.recycle()
                val bytes = baos.toByteArray()
                val header = "HTTP/1.1 200 OK\r\nContent-Type: image/jpeg\r\nContent-Length: ${bytes.size}\r\nCache-Control: public, max-age=86400\r\nConnection: close\r\n\r\n"
                out.write(header.toByteArray(Charsets.UTF_8))
                out.write(bytes)
                out.flush()
                return
            }
        } catch (_: Exception) {
        }
        serveMedia(out, rel, null, false)
    }

    private fun buildShortcutsJson(): String {
        val presets = listOf(
            "Camera (DCIM)" to "DCIM",
            "Pictures" to "Pictures",
            "Movies" to "Movies",
            "Download" to "Download",
            "WhatsApp Images" to "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Images",
            "WhatsApp Video" to "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Video"
        )
        val arr = JSONArray()
        arr.put(JSONObject().put("label", "All Storage").put("path", ""))
        for ((label, rel) in presets) {
            if (File(rootDir, rel).isDirectory) {
                arr.put(JSONObject().put("label", label).put("path", rel))
            }
        }
        return arr.toString()
    }

    private fun serveList(out: OutputStream, rel: String) {
        val dir = safeResolve(rel)
        if (dir == null || !dir.isDirectory) {
            serveJson(out, JSONObject().put("error", "Folder not accessible").toString(), 404)
            return
        }
        val items = JSONArray()
        for (f in (dir.listFiles() ?: emptyArray())) {
            if (f.name.startsWith(".")) continue
            val relItem = f.canonicalPath.removePrefix(rootDir.path).trimStart(File.separatorChar)
                .replace(File.separatorChar, '/')
            if (f.isDirectory) {
                items.put(
                    JSONObject()
                        .put("name", f.name)
                        .put("path", relItem)
                        .put("type", "dir")
                        .put("size", 0)
                        .put("size_str", "")
                        .put("mtime", 0)
                )
            } else if (f.isFile) {
                val ext = f.extension.lowercase(Locale.US)
                val type = when {
                    ext in IMAGE_EXTS -> "image"
                    ext in VIDEO_EXTS -> "video"
                    else -> continue
                }
                items.put(
                    JSONObject()
                        .put("name", f.name)
                        .put("path", relItem)
                        .put("type", type)
                        .put("size", f.length())
                        .put("size_str", formatSize(f.length()))
                        .put("mtime", f.lastModified() / 1000.0)
                )
            }
        }
        serveJson(out, JSONObject().put("path", rel).put("items", items).toString())
    }

    private fun serveMedia(out: OutputStream, rel: String, rangeHeader: String?, headOnly: Boolean) {
        val file = safeResolve(rel)
        if (file == null || !file.isFile) {
            sendText(out, 404, "File not found")
            return
        }
        val fileLen = file.length()
        val mime = guessMime(file.extension.lowercase(Locale.US))
        var start = 0L
        var end = fileLen - 1
        var status = 200

        if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
            val bounds = rangeHeader.removePrefix("bytes=").substringBefore(",").split("-")
            if (bounds.isNotEmpty() && bounds[0].isNotEmpty()) start = bounds[0].toLongOrNull() ?: 0L
            if (bounds.size > 1 && bounds[1].isNotEmpty()) end = minOf(bounds[1].toLongOrNull() ?: (fileLen - 1), fileLen - 1)
            if (start >= fileLen || start > end) {
                val err = "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$fileLen\r\nConnection: close\r\n\r\n"
                out.write(err.toByteArray(Charsets.UTF_8))
                out.flush()
                return
            }
            status = 206
        }

        val length = end - start + 1
        val header = buildString {
            append(if (status == 206) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
            append("Content-Type: $mime\r\n")
            append("Accept-Ranges: bytes\r\n")
            append("Content-Length: $length\r\n")
            if (status == 206) append("Content-Range: bytes $start-$end/$fileLen\r\n")
            append("Cache-Control: public, max-age=3600\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(header.toByteArray(Charsets.UTF_8))
        if (headOnly) {
            out.flush()
            return
        }

        RandomAccessFile(file, "r").use { raf ->
            raf.seek(start)
            val buf = ByteArray(256 * 1024)
            var remaining = length
            while (remaining > 0) {
                val read = raf.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                if (read <= 0) break
                out.write(buf, 0, read)
                remaining -= read
            }
        }
        out.flush()
    }

    private fun parseQueryParam(query: String, key: String): String {
        for (pair in query.split("&")) {
            val eq = pair.indexOf('=')
            if (eq > 0 && pair.substring(0, eq) == key) {
                return URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
            }
        }
        return ""
    }

    private fun formatSize(bytes: Long): String {
        var v = bytes.toDouble()
        val units = arrayOf("B", "KB", "MB", "GB")
        var idx = 0
        while (v >= 1024 && idx < units.lastIndex) {
            v /= 1024
            idx++
        }
        return if (idx == 0) "$bytes B" else String.format(Locale.US, "%.1f %s", v, units[idx])
    }

    private fun guessMime(ext: String): String = when (ext) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        "bmp" -> "image/bmp"
        "mp4", "m4v" -> "video/mp4"
        "webm" -> "video/webm"
        "mkv" -> "video/x-matroska"
        "mov" -> "video/quicktime"
        "3gp" -> "video/3gpp"
        "avi" -> "video/x-msvideo"
        else -> "application/octet-stream"
    }

    companion object {
        const val PORT = 8080
        private val IMAGE_EXTS = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "avif")
        private val VIDEO_EXTS = setOf("mp4", "webm", "mkv", "mov", "m4v", "3gp", "avi")
    }
}
