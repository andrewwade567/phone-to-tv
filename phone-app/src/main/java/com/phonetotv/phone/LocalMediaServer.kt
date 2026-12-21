package com.phonetotv.phone

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaScannerConnection
import android.os.Environment
import android.provider.MediaStore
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
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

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
        startDiscoveryBeacon()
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


    private fun startDiscoveryBeacon() {
        pool.execute {
            var udpSocket: DatagramSocket? = null
            var lastBroadcastIp = ""
            try {
                while (running) {
                    try {
                        val ip = MainActivity.getLocalWifiIp()
                        if (ip != "127.0.0.1") {
                            if (udpSocket == null || ip != lastBroadcastIp) {
                                try { udpSocket?.close() } catch (_: Exception) {}
                                udpSocket = DatagramSocket().apply { broadcast = true }
                                lastBroadcastIp = ip
                            }
                            val sock = udpSocket ?: continue
                            val castFlag = when { CameraStreamHolder.isCameraStreaming -> "2"; ScreenCastHolder.isCasting -> "1"; else -> "0" }
                            val payload = "PHONETOTV:$ip:$PORT:$castFlag".toByteArray(Charsets.UTF_8)
                            val targets = LinkedHashSet<InetAddress>()
                            try { targets.add(InetAddress.getByName("255.255.255.255")) } catch (_: Exception) {}
                            val lastDot = ip.lastIndexOf('.')
                            if (lastDot > 0) {
                                try { targets.add(InetAddress.getByName(ip.substring(0, lastDot) + ".255")) } catch (_: Exception) {}
                            }
                            try {
                                val ifaces = NetworkInterface.getNetworkInterfaces()
                                while (ifaces != null && ifaces.hasMoreElements()) {
                                    val nif = ifaces.nextElement()
                                    if (nif.isLoopback || !nif.isUp) continue
                                    for (ia in nif.interfaceAddresses) {
                                        val b = ia.broadcast
                                        if (b != null) targets.add(b)
                                    }
                                }
                            } catch (_: Exception) {}

                            for (target in targets) {
                                try {
                                    sock.send(DatagramPacket(payload, payload.size, target, DISCOVERY_PORT))
                                } catch (_: Exception) {}
                            }
                        }
                    } catch (_: Exception) {
                        try { udpSocket?.close() } catch (_: Exception) {}
                        udpSocket = null
                        lastBroadcastIp = ""
                    }
                    try { Thread.sleep(1000L) } catch (_: InterruptedException) { break }
                }
            } catch (_: Exception) {
            } finally {
                try { udpSocket?.close() } catch (_: Exception) {}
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
                    path == "/camera" -> serveCameraHtml(out)
                    path == "/camera.mjpeg" -> { s.sendBufferSize = 160 * 1024; serveCameraMjpeg(BufferedOutputStream(s.getOutputStream(), 64 * 1024)) }
                    path == "/api/camera/status" -> serveCameraStatus(out)
                    path == "/api/ping" -> servePing(out)
                    path == "/api/cast/status" -> serveCastStatus(out)
                    path == "/api/remote" -> serveRemoteAction(out, parseQueryParam(query, "action"))
                    path == "/screen.mjpeg" -> { s.sendBufferSize = 160 * 1024; serveScreenMjpeg(BufferedOutputStream(s.getOutputStream(), 64 * 1024)) }
                    path == "/screen.jpg" -> serveScreenJpg(out)
                    path == "/screen.wav" -> serveScreenWav(out)
                    path == "/screen.pcm" -> serveScreenPcm(out)
                    path == "/api/shortcuts" -> serveJson(out, buildShortcutsJson())
                    path == "/api/list" -> serveList(out, parseQueryParam(query, "path"))
                    path == "/api/delete" -> serveDeleteMedia(out, parseQueryParam(query, "path"))
                    path.startsWith("/thumb/") -> serveThumb(out, path.removePrefix("/thumb/"))
                    path.startsWith("/media/") -> serveMedia(out, path.removePrefix("/media/"), headers["range"], method == "HEAD")
                    else -> sendText(out, 404, "Not Found")
                }
            } catch (_: Exception) {
            }
        }
    }


    private fun serveDeleteMedia(out: OutputStream, rawRelPath: String) {
        val cleanPath = rawRelPath.trim().trimStart('/')
        if (cleanPath.isEmpty()) {
            serveJson(out, JSONObject().put("ok", false).put("error", "Missing file path").toString())
            return
        }
        try {
            val target = File(rootDir, cleanPath).canonicalFile
            val rootPrefix = rootDir.path + File.separator
            if (!target.path.startsWith(rootPrefix) || !target.exists() || !target.isFile) {
                serveJson(out, JSONObject().put("ok", false).put("error", "File not found").toString())
                return
            }
            val ext = target.extension.lowercase(Locale.US)
            if (ext !in IMAGE_EXTS && ext !in VIDEO_EXTS) {
                serveJson(out, JSONObject().put("ok", false).put("error", "Only photos and videos can be deleted").toString())
                return
            }

            val absPath = target.absolutePath
            var deleted = target.delete()
            if (!deleted && target.exists()) {
                try {
                    val rows = context.contentResolver.delete(
                        MediaStore.Files.getContentUri("external"),
                        "${MediaStore.MediaColumns.DATA}=?",
                        arrayOf(absPath)
                    )
                    deleted = rows > 0 || !target.exists()
                } catch (_: Exception) {
                }
            }

            if (deleted || !target.exists()) {
                try {
                    context.contentResolver.delete(
                        MediaStore.Files.getContentUri("external"),
                        "${MediaStore.MediaColumns.DATA}=?",
                        arrayOf(absPath)
                    )
                } catch (_: Exception) {
                }
                try {
                    MediaScannerConnection.scanFile(context, arrayOf(absPath), null, null)
                } catch (_: Exception) {
                }
                serveJson(out, JSONObject().put("ok", true).put("deleted", cleanPath).toString())
            } else {
                serveJson(
                    out,
                    JSONObject()
                        .put("ok", false)
                        .put("error", "Could not delete file. Grant All Storage Access on phone.")
                        .toString()
                )
            }
        } catch (e: Exception) {
            serveJson(out, JSONObject().put("ok", false).put("error", e.message ?: "Delete failed").toString())
        }
    }

    private fun servePing(out: OutputStream) {
        val json = JSONObject()
            .put("app", "phone-to-tv")
            .put("port", PORT)
            .put("casting", ScreenCastHolder.isCasting)
            .put("camera", CameraStreamHolder.isCameraStreaming)
            .toString()
        serveJson(out, json)
    }

    private fun serveRemoteAction(out: OutputStream, action: String) {
        val enabled = RemoteControlAccessibilityService.isEnabled
        val ok = if (enabled) RemoteControlAccessibilityService.handleAction(action) else false
        val json = JSONObject()
            .put("ok", ok)
            .put("enabled", enabled)
            .put("action", action)
            .toString()
        serveJson(out, json)
    }

    private fun serveCameraStatus(out: OutputStream) {
        val json = JSONObject()
            .put("active", CameraStreamHolder.isCameraStreaming)
            .put("hasFrame", CameraStreamHolder.latestJpeg != null)
            .put("front", CameraStreamHolder.isFrontCamera)
            .put("seq", CameraStreamHolder.frameSeq)
            .toString()
        serveJson(out, json)
    }

    private fun serveCameraMjpeg(out: OutputStream) {
        val boundary = "phonetotvcam"
        val header = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: multipart/x-mixed-replace; boundary=$boundary\r\n")
            append("Cache-Control: no-store, no-cache\r\n")
            append("Connection: close\r\n\r\n")
        }.toByteArray(Charsets.UTF_8)
        out.write(header)
        out.flush()

        var lastSeq = -1L
        while (running && CameraStreamHolder.isCameraStreaming) {
            val pair = CameraStreamHolder.awaitNextFrame(lastSeq, 1000L) ?: continue
            val (seq, jpg) = pair
            if (seq == lastSeq) continue
            lastSeq = seq
            val partHead = ("--$boundary\r\nContent-Type: image/jpeg\r\nContent-Length: ${jpg.size}\r\n\r\n").toByteArray(Charsets.UTF_8)
            out.write(partHead)
            out.write(jpg)
            out.write("\r\n".toByteArray(Charsets.UTF_8))
            out.flush()
        }
    }

    private fun serveCameraHtml(out: OutputStream) {
        val html = """<!DOCTYPE html>
<html lang="en"><head><meta charset="UTF-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Live Camera - Phone to TV</title>
<style>
  * { box-sizing: border-box; margin: 0; padding: 0; }
  html, body { width: 100vw; height: 100vh; background: #000; overflow: hidden; font-family: system-ui, sans-serif; color: #fff; }
  #stage { width: 100vw; height: 100vh; display: flex; align-items: center; justify-content: center; position: relative; }
  #camImg { width: 100vw; height: 100vh; object-fit: contain; transition: transform 0.2s ease; }
  #camImg.fill { object-fit: cover; }
  #badge { position: fixed; top: 18px; left: 22px; background: rgba(15,23,42,0.75); border: 1px solid #ef4444; color: #f8fafc; padding: 7px 14px; border-radius: 999px; font-size: 14px; font-weight: 700; display: flex; align-items: center; gap: 8px; }
  .dot { width: 10px; height: 10px; border-radius: 50%; background: #ef4444; display: inline-block; }
  #hint { position: fixed; bottom: 18px; left: 50%; transform: translateX(-50%); background: rgba(15,23,42,0.78); color: #e2e8f0; padding: 8px 18px; border-radius: 10px; font-size: 14px; font-weight: 600; transition: opacity 0.4s; }
  #waitBox { position: fixed; inset: 0; display: flex; flex-direction: column; align-items: center; justify-content: center; background: #0b1120; text-align: center; padding: 24px; }
  #waitBox.hidden { display: none; }
</style></head>
<body>
<div id="stage"><img id="camImg" src="" alt="Live Camera"></div>
<div id="badge"><span class="dot"></span>LIVE CAMERA</div>
<div id="hint">OK: Full Screen Fit / Fill  •  Up: Rotate 90&deg;  •  Back: Gallery</div>
<div id="waitBox">
  <h2 style="font-size:28px;color:#34d399;margin-bottom:10px;">Waiting for Mobile Live Camera...</h2>
  <p style="font-size:17px;color:#94a3b8;">Open <b>Phone Media Server</b> on your phone and tap <b>Live Camera to TV</b>.</p>
</div>
<script>
  const img = document.getElementById('camImg');
  const waitBox = document.getElementById('waitBox');
  const hint = document.getElementById('hint');
  let fillMode = false, rot = 0, streaming = false, hintTimer = null;

  function flashHint(msg) {
    hint.textContent = msg;
    hint.style.opacity = '1';
    if (hintTimer) clearTimeout(hintTimer);
    hintTimer = setTimeout(() => { hint.style.opacity = '0'; }, 3500);
  }
  flashHint('OK: Full Screen Fit / Fill  •  Up: Rotate 90\u00b0  •  Back: Gallery');

  function startStream() {
    if (streaming) return;
    streaming = true;
    waitBox.classList.add('hidden');
    img.src = '/camera.mjpeg?t=' + Date.now();
  }

  function stopStream() {
    streaming = false;
    img.src = '';
    waitBox.classList.remove('hidden');
  }

  async function poll() {
    try {
      const r = await fetch('/api/camera/status');
      const d = await r.json();
      if (d && d.active) startStream();
      else stopStream();
    } catch (e) {}
  }
  poll();
  setInterval(poll, 1200);

  document.addEventListener('keydown', e => {
    if (e.key === 'Enter' || e.key === ' ') {
      e.preventDefault();
      fillMode = !fillMode;
      img.classList.toggle('fill', fillMode);
      flashHint(fillMode ? 'Screen: Full Fill' : 'Screen: Fit');
    } else if (e.key === 'ArrowUp') {
      e.preventDefault();
      rot = (rot + 90) % 360;
      img.style.transform = 'rotate(' + rot + 'deg)';
      flashHint('Rotated: ' + rot + '\u00b0');
    } else if (e.key === 'Escape' || e.key === 'Backspace') {
      e.preventDefault();
      window.location.href = '/';
    }
  });
</script>
</body></html>"""
        val bytes = html.toByteArray(Charsets.UTF_8)
        val headers = "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"
        out.write(headers.toByteArray(Charsets.UTF_8))
        out.write(bytes)
        out.flush()
    }

    private fun serveCastStatus(out: OutputStream) {
        val json = JSONObject()
            .put("active", ScreenCastHolder.isCasting)
            .put("hasFrame", ScreenCastHolder.latestJpeg != null)
            .put("hasAudio", ScreenCastHolder.isAudioActive)
            .put("remoteEnabled", RemoteControlAccessibilityService.isEnabled)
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

    private fun buildStreamingWavHeader(sampleRate: Int, channels: Int, bitsPerSample: Int): ByteArray {
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val blockAlign = channels * bitsPerSample / 8
        val dataSize = 0x7FFF0000
        val riffSize = dataSize + 36
        val h = ByteArray(44)
        fun putStr(off: Int, s: String) { for (i in s.indices) h[off + i] = s[i].code.toByte() }
        fun putInt(off: Int, v: Int) {
            h[off] = (v and 0xff).toByte()
            h[off + 1] = ((v shr 8) and 0xff).toByte()
            h[off + 2] = ((v shr 16) and 0xff).toByte()
            h[off + 3] = ((v shr 24) and 0xff).toByte()
        }
        fun putShort(off: Int, v: Int) {
            h[off] = (v and 0xff).toByte()
            h[off + 1] = ((v shr 8) and 0xff).toByte()
        }
        putStr(0, "RIFF")
        putInt(4, riffSize)
        putStr(8, "WAVE")
        putStr(12, "fmt ")
        putInt(16, 16)
        putShort(20, 1) // PCM
        putShort(22, channels)
        putInt(24, sampleRate)
        putInt(28, byteRate)
        putShort(32, blockAlign)
        putShort(34, bitsPerSample)
        putStr(36, "data")
        putInt(40, dataSize)
        return h
    }

    private fun serveScreenWav(out: OutputStream) {
        if (!ScreenCastHolder.isCasting || !ScreenCastHolder.isAudioActive) {
            sendText(out, 204, "No Audio")
            return
        }
        val header = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: audio/wav\r\n" +
            "Cache-Control: no-store, no-cache\r\n" +
            "Connection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.UTF_8))
        out.write(buildStreamingWavHeader(ScreenCastService.AUDIO_SAMPLE_RATE, 1, 16))
        out.flush()

        val q = ScreenCastHolder.subscribeAudio()
        try {
            while (running && ScreenCastHolder.isCasting && ScreenCastHolder.isAudioActive) {
                val chunk = q.poll(500, TimeUnit.MILLISECONDS) ?: continue
                out.write(chunk)
                out.flush()
            }
        } catch (_: Exception) {
        } finally {
            ScreenCastHolder.unsubscribeAudio(q)
        }
    }

    private fun serveScreenPcm(out: OutputStream) {
        if (!ScreenCastHolder.isCasting || !ScreenCastHolder.isAudioActive) {
            sendText(out, 204, "No Audio")
            return
        }
        val header = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: application/octet-stream\r\n" +
            "Cache-Control: no-store, no-cache\r\n" +
            "Connection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.UTF_8))
        out.flush()

        val q = ScreenCastHolder.subscribeAudio()
        try {
            while (running && ScreenCastHolder.isCasting && ScreenCastHolder.isAudioActive) {
                val chunk = q.poll(500, TimeUnit.MILLISECONDS) ?: continue
                out.write(chunk)
                out.flush()
            }
        } catch (_: Exception) {
        } finally {
            ScreenCastHolder.unsubscribeAudio(q)
        }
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
                ScreenCastHolder.awaitNextFrame(lastSentSeq, 400L)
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
    overflow: hidden;
  }
  #stage.live { display: flex; }
  #castImg {
    width: 100vw; height: 100vh; object-fit: contain; object-position: center center;
    background: #000; display: block;
    transition: transform 0.18s ease;
  }
  #castImg.cover { object-fit: cover; }
  #osd {
    position: fixed; bottom: 26px; left: 50%; transform: translateX(-50%);
    background: rgba(10, 15, 28, 0.92); border: 2px solid #facc15; color: #facc15;
    padding: 10px 22px; border-radius: 12px; font-size: 1rem; font-weight: 700;
    opacity: 0; transition: opacity 0.25s ease; pointer-events: none; z-index: 20;
    white-space: nowrap;
  }
  #osd.show { opacity: 1; }
  #waitWrap {
    position: fixed; inset: 0; display: flex; flex-direction: column; align-items: center; justify-content: center;
    background: linear-gradient(135deg, #070b14 0%, #0f172a 60%, #09182d 100%);
    padding: 28px;
  }
  #waitWrap.hidden { display: none; }
  .card {
    max-width: 680px; width: 100%; background: rgba(19, 28, 46, 0.94);
    border: 2px solid #25344f; border-radius: 22px; padding: 32px; text-align: left;
  }
  .pill {
    display: inline-block; background: rgba(52, 211, 153, 0.16); color: #34d399;
    padding: 5px 12px; border-radius: 999px; font-size: 0.82rem; font-weight: 800; letter-spacing: 0.04em;
  }
  h1 { font-size: 1.85rem; margin-top: 12px; font-weight: 800; }
  p { color: #94a3b8; margin-top: 8px; font-size: 1rem; line-height: 1.45; }
  .steps { margin-top: 18px; display: flex; flex-direction: column; gap: 10px; }
  .step {
    background: #0d1526; border: 1px solid #25344f; border-radius: 14px; padding: 12px 16px;
    font-size: 1rem; color: #e2e8f0;
  }
  .step b { color: #34d399; }
  .actions { margin-top: 22px; display: flex; gap: 14px; flex-wrap: wrap; }
  .btn {
    background: #131c2e; color: #f8fafc; border: 3px solid #25344f; border-radius: 12px;
    padding: 11px 22px; font-size: 1rem; font-weight: 700; cursor: pointer;
  }
  .btn:focus, .btn:hover {
    outline: none; background: #facc15; color: #070b14; border-color: #ffffff;
    transform: scale(1.05);
  }
  .credit { margin-top: 16px; color: #cbd5e1; font-size: 0.95rem; font-weight: 700; }
</style>
</head>
<body>
  <div id="stage">
    <img id="castImg" alt="Live Phone Screen">
    <div id="osd"></div>
  </div>
  <div id="waitWrap">
    <div class="card">
      <span class="pill">SAME WI-FI &bull; REMOTE SWIPE CONTROL &bull; TV AUDIO</span>
      <h1>Google Photos &mdash; Live Phone Cast</h1>
      <p>Control Google Photos hands-free right from your Redmi TV remote!</p>
      <div class="steps">
        <div class="step"><b>Right / Left</b> = Next / Previous Photo in Google Photos.</div>
        <div class="step"><b>OK</b> = Full Horizontal Screen / Normal Screen &bull; <b>Down</b> = Play / Pause Video.</div>
        <div class="step"><b>Up</b> = Zoom (100% / 120% / 140%).</div>
      </div>
      <div class="actions">
        <button class="btn" id="backBtn" onclick="window.location.href='/'">Back to Phone Storage</button>
      </div>
    </div>
    <div class="credit">Developed by Vinay Pasilkar</div>
  </div>
<script>
  const stage = document.getElementById('stage');
  const waitWrap = document.getElementById('waitWrap');
  const castImg = document.getElementById('castImg');
  const osd = document.getElementById('osd');
  let isLive = false;
  let remoteEnabled = false;
  let audioRunning = false;
  let audioAbort = null;
  let audioCtx = null;
  let horizontalFull = false;
  let manualZoom = 1.0;
  let lastIsLandscape = null;
  let osdTimer = null;

  function showOsd(msg) {
    osd.textContent = msg;
    osd.classList.add('show');
    clearTimeout(osdTimer);
    osdTimer = setTimeout(() => osd.classList.remove('show'), 2200);
  }

  function applyTransform() {
    castImg.classList.remove('cover');
    const isLand = (lastIsLandscape === true);
    if (horizontalFull || isLand) {
      castImg.classList.add('cover');
    }
    castImg.style.transform = 'scale(' + manualZoom.toFixed(2) + ')';
  }

  function reloadMjpeg() {
    castImg.src = '';
    setTimeout(() => {
      if (isLive) castImg.src = '/screen.mjpeg?t=' + Date.now();
    }, 60);
  }

  async function sendRemote(action, label) {
    try {
      const r = await fetch('/api/remote?action=' + encodeURIComponent(action), { cache: 'no-store' });
      const d = await r.json();
      if (d.ok) {
        showOsd(label);
      } else if (!d.enabled) {
        showOsd('Enable "TV Remote Swipe Control" in Phone App first');
      }
    } catch (_) {}
  }

  async function startPcmAudio() {
    if (audioRunning) return;
    audioRunning = true;
    try {
      const AC = window.AudioContext || window.webkitAudioContext;
      if (!audioCtx) audioCtx = new AC({ sampleRate: 44100 });
      if (audioCtx.state === 'suspended') await audioCtx.resume();
      audioAbort = new AbortController();
      const resp = await fetch('/screen.pcm?t=' + Date.now(), { signal: audioAbort.signal, cache: 'no-store' });
      if (!resp.ok || !resp.body) { audioRunning = false; return; }
      const reader = resp.body.getReader();
      let nextTime = audioCtx.currentTime + 0.06;
      let leftover = null;

      while (audioRunning) {
        const res = await reader.read();
        if (res.done) break;
        let bytes = res.value;
        if (leftover) {
          const merged = new Uint8Array(leftover.length + bytes.length);
          merged.set(leftover, 0);
          merged.set(bytes, leftover.length);
          bytes = merged;
          leftover = null;
        }
        const usableLen = bytes.length & ~1;
        if (bytes.length > usableLen) leftover = bytes.slice(usableLen);
        const samples = usableLen / 2;
        if (samples <= 0) continue;

        const dv = new DataView(bytes.buffer, bytes.byteOffset, usableLen);
        const audioBuf = audioCtx.createBuffer(1, samples, 44100);
        const ch = audioBuf.getChannelData(0);
        for (let i = 0; i < samples; i++) {
          ch[i] = dv.getInt16(i * 2, true) / 32768.0;
        }
        const src = audioCtx.createBufferSource();
        src.buffer = audioBuf;
        src.connect(audioCtx.destination);
        const now = audioCtx.currentTime;
        if (nextTime < now + 0.02 || nextTime > now + 0.35) nextTime = now + 0.06;
        src.start(nextTime);
        nextTime += audioBuf.duration;
      }
    } catch (_) {
    } finally {
      audioRunning = false;
    }
  }

  function stopPcmAudio() {
    audioRunning = false;
    if (audioAbort) {
      try { audioAbort.abort(); } catch (_) {}
      audioAbort = null;
    }
  }

  function startStream(hasAudio, w, h, hasRemote) {
    remoteEnabled = hasRemote;
    const isLandNow = (w > 0 && h > 0) ? (w > h) : lastIsLandscape;
    const orientationFlipped = (lastIsLandscape !== null && isLandNow !== null && isLandNow !== lastIsLandscape);
    if (isLandNow !== null) lastIsLandscape = isLandNow;

    if (!isLive) {
      isLive = true;
      waitWrap.classList.add('hidden');
      stage.classList.add('live');
      applyTransform();
      castImg.src = '/screen.mjpeg?t=' + Date.now();
      showOsd(hasRemote ? 'Left/Right: Swipe  •  OK: Fullscreen  •  Down: Play/Pause' : 'OK: Full Horizontal Screen  •  Up: Zoom');
    } else if (orientationFlipped) {
      manualZoom = 1.0;
      horizontalFull = false;
      applyTransform();
      reloadMjpeg();
    }

    if (hasAudio && !audioRunning) startPcmAudio();
    if (!hasAudio && audioRunning) stopPcmAudio();
  }

  function stopStream() {
    if (!isLive) return;
    isLive = false;
    lastIsLandscape = null;
    horizontalFull = false;
    manualZoom = 1.0;
    castImg.src = '';
    stopPcmAudio();
    stage.classList.remove('live');
    waitWrap.classList.remove('hidden');
    document.getElementById('backBtn').focus();
  }

  castImg.onerror = () => {
    if (isLive) {
      setTimeout(() => { if (isLive) castImg.src = '/screen.mjpeg?t=' + Date.now(); }, 700);
    }
  };

  document.addEventListener('keydown', (e) => {
    if (!isLive) return;
    if (audioCtx && audioCtx.state === 'suspended') audioCtx.resume().catch(() => {});
    if (e.key === 'ArrowRight') {
      e.preventDefault();
      sendRemote('next', 'Next Photo ▶');
    } else if (e.key === 'ArrowLeft') {
      e.preventDefault();
      sendRemote('prev', '◀ Previous Photo');
    } else if (e.key === 'ArrowDown') {
      e.preventDefault();
      sendRemote('tap', 'Play / Pause');
    } else if (e.key === 'Enter' || e.key === ' ') {
      e.preventDefault();
      horizontalFull = !horizontalFull;
      manualZoom = 1.0;
      applyTransform();
      showOsd(horizontalFull ? 'Full Horizontal Screen (OK to exit)' : 'Normal Screen');
    } else if (e.key === 'ArrowUp') {
      e.preventDefault();
      const levels = [1.0, 1.2, 1.4, 1.6];
      const idx = levels.findIndex(v => Math.abs(v - manualZoom) < 0.05);
      manualZoom = levels[(idx + 1) % levels.length];
      applyTransform();
      showOsd('Zoom: ' + Math.round(manualZoom * 100) + '%');
    }
  });

  async function pollStatus() {
    try {
      const r = await fetch('/api/cast/status', { cache: 'no-store' });
      const d = await r.json();
      if (d.active) startStream(!!d.hasAudio, d.width || 0, d.height || 0, !!d.remoteEnabled);
      else stopStream();
    } catch (_) {}
  }

  document.getElementById('backBtn').focus();
  pollStatus();
  setInterval(pollStatus, 600);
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
            val decoded = URLDecoder.decode(relPath.replace("+", "%2B"), "UTF-8").trimStart('/')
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
        "jpg", "jpeg", "jfif" -> "image/jpeg"
        "png" -> "image/png"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        "bmp" -> "image/bmp"
        "avif" -> "image/avif"
        "heic", "heif" -> "image/heic"
        "tif", "tiff" -> "image/tiff"
        "mp4", "m4v" -> "video/mp4"
        "webm" -> "video/webm"
        "mkv" -> "video/x-matroska"
        "mov" -> "video/quicktime"
        "3gp" -> "video/3gpp"
        "3g2" -> "video/3gpp2"
        "avi" -> "video/x-msvideo"
        "ts", "mts", "m2ts" -> "video/mp2t"
        "flv", "f4v" -> "video/x-flv"
        "wmv", "asf" -> "video/x-ms-wmv"
        "mpg", "mpeg", "vob" -> "video/mpeg"
        "ogv" -> "video/ogg"
        else -> "application/octet-stream"
    }

    companion object {
        const val PORT = 8080
        const val DISCOVERY_PORT = 45678
        private val IMAGE_EXTS = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "avif", "heic", "heif", "jfif", "tif", "tiff")
        private val VIDEO_EXTS = setOf(
            "mp4", "webm", "mkv", "mov", "m4v", "3gp", "3g2", "avi",
            "ts", "mts", "m2ts", "flv", "f4v", "wmv", "asf", "mpg", "mpeg", "ogv", "vob", "divx", "rmvb"
        )
    }
}
