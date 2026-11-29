package expo.modules.localshareserver

import android.util.Base64
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition
import org.json.JSONArray
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

private data class SharedItem(
  val kind: String,
  val id: String,
  val name: String,
  val mime: String,
  val size: Long,
  val path: String?,
  val textContent: String?
)

private class ActiveSession(
  val token: String,
  val code: String,
  val expiresAt: Long,
  val items: List<SharedItem>,
  val masterKeyBytes: ByteArray?,
  val serverSocket: ServerSocket
) {
  val failedUnlockAttempts = AtomicInteger(0)
}

class LocalShareServerModule : Module() {
  companion object {
    private val FILE_MAGIC = byteArrayOf(0x44, 0x56, 0x46, 0x31) // "DVF1"
    private const val FILE_HEADER_LEN = 16
    private const val MIN_ENCRYPTED_LEN = 32
    private val FILE_AAD = "docvault-file-v1".toByteArray(Charsets.UTF_8)
    private const val MAX_UNLOCK_ATTEMPTS = 10
    private const val STREAM_BUFFER_SIZE = 65536
  }

  private val lock = Any()
  @Volatile
  private var activeSession: ActiveSession? = null
  private val clientPool = Executors.newCachedThreadPool()
  private val scheduler = Executors.newSingleThreadScheduledExecutor()
  private var expiryFuture: ScheduledFuture<*>? = null
  private val random = SecureRandom()

  override fun definition() = ModuleDefinition {
    Name("LocalShareServer")

    Function("isSupported") {
      true
    }

    Function("getLocalIpAddress") {
      findLanIpAddress()
    }

    AsyncFunction("startServer") { itemsJson: String, masterKeyBase64: String?, code: String, ttlSec: Int ->
      val rawArray = JSONArray(itemsJson)
      if (rawArray.length() == 0) {
        throw IllegalArgumentException("No items selected to share")
      }

      val keyBytes = if (!masterKeyBase64.isNullOrEmpty()) {
        Base64.decode(masterKeyBase64, Base64.DEFAULT)
      } else {
        null
      }

      val items = ArrayList<SharedItem>(rawArray.length())
      for (i in 0 until rawArray.length()) {
        val obj = rawArray.getJSONObject(i)
        val kind = obj.optString("kind", "file")
        val id = obj.optString("id", "item-$i")
        val name = obj.optString("name", "file-$i")
        val mime = obj.optString("mime", "application/octet-stream").ifEmpty { "application/octet-stream" }

        if (kind == "note") {
          val text = obj.optString("textContent", "")
          val textLen = text.toByteArray(Charsets.UTF_8).size.toLong()
          items.add(SharedItem("note", id, name, "text/plain; charset=utf-8", textLen, null, text))
        } else {
          val rawPath = obj.optString("path", "").removePrefix("file://")
          val file = File(rawPath)
          if (!file.exists() || !file.isFile) {
            throw IllegalArgumentException("File not found on device: $name")
          }
          val isEnc = isEncryptedVaultFile(file)
          if (isEnc && (keyBytes == null || keyBytes.size != 32)) {
            throw IllegalStateException("Vault master key unavailable to serve encrypted files")
          }
          val plainSize = if (isEnc) (file.length() - MIN_ENCRYPTED_LEN).coerceAtLeast(0L) else file.length()
          items.add(SharedItem("file", id, name, mime, plainSize, rawPath, null))
        }
      }

      val ip = findLanIpAddress()
        ?: throw IllegalStateException("Connect your phone and PC to the same Wi-Fi network or mobile hotspot to create a local link.")

      val cleanCode = code.replace(Regex("\\s+"), "")
      val token = generateToken()
      val safeTtl = ttlSec.coerceIn(30, 86400)
      val expiresAt = System.currentTimeMillis() + safeTtl * 1000L

      val serverSocket = ServerSocket(0).apply {
        reuseAddress = true
      }
      val port = serverSocket.localPort
      val session = ActiveSession(token, cleanCode, expiresAt, items, keyBytes, serverSocket)

      synchronized(lock) {
        stopServerLocked()
        activeSession = session
        expiryFuture = scheduler.schedule({
          synchronized(lock) {
            if (activeSession === session) {
              stopServerLocked()
            }
          }
        }, safeTtl.toLong(), TimeUnit.SECONDS)
      }

      val acceptThread = Thread {
        runAcceptLoop(session)
      }.apply {
        isDaemon = true
        name = "DocVault-LocalShare-$port"
      }
      acceptThread.start()

      val baseUrl = "http://$ip:$port"
      val url = "$baseUrl/s/$token"
      mapOf(
        "url" to url,
        "baseUrl" to baseUrl,
        "ip" to ip,
        "port" to port,
        "token" to token,
        "expiresAt" to expiresAt
      )
    }

    Function("stopServer") {
      synchronized(lock) {
        stopServerLocked()
      }
      true
    }

    Function("isRunning") {
      synchronized(lock) {
        val s = activeSession
        s != null && !s.serverSocket.isClosed && System.currentTimeMillis() < s.expiresAt
      }
    }

    OnDestroy {
      synchronized(lock) {
        stopServerLocked()
      }
      clientPool.shutdownNow()
      scheduler.shutdownNow()
    }
  }

  private fun stopServerLocked() {
    expiryFuture?.cancel(false)
    expiryFuture = null
    val prev = activeSession
    activeSession = null
    if (prev != null) {
      try {
        prev.serverSocket.close()
      } catch (_: Exception) {
      }
    }
  }

  private fun runAcceptLoop(session: ActiveSession) {
    while (!session.serverSocket.isClosed && activeSession === session) {
      try {
        val socket = session.serverSocket.accept()
        clientPool.execute {
          handleClient(socket, session)
        }
      } catch (_: Exception) {
        break
      }
    }
  }

  private fun handleClient(socket: Socket, session: ActiveSession) {
    try {
      socket.soTimeout = 15_000
      val input = BufferedInputStream(socket.getInputStream())
      val out = socket.getOutputStream()

      val requestLine = readLineCrlf(input, 4096) ?: return
      val parts = requestLine.split(' ')
      if (parts.size < 2) {
        sendTextResponse(out, 400, "Bad Request", "text/plain; charset=utf-8", "Bad Request")
        return
      }
      val method = parts[0].uppercase()
      val rawTarget = parts[1]

      // Drain headers
      var headerCount = 0
      while (headerCount < 64) {
        val line = readLineCrlf(input, 8192) ?: break
        if (line.isEmpty()) break
        headerCount++
      }

      if (method != "GET" && method != "HEAD") {
        sendTextResponse(out, 405, "Method Not Allowed", "text/plain; charset=utf-8", "Method Not Allowed")
        return
      }

      if (System.currentTimeMillis() > session.expiresAt || activeSession !== session) {
        synchronized(lock) {
          if (activeSession === session) stopServerLocked()
        }
        sendTextResponse(
          out,
          410,
          "Gone",
          "text/html; charset=utf-8",
          buildStatusPage("Share Expired", "This share session has expired. Start a new share in DocVault on your phone.")
        )
        return
      }

      val qIdx = rawTarget.indexOf('?')
      val path = if (qIdx >= 0) rawTarget.substring(0, qIdx) else rawTarget
      val query = if (qIdx >= 0) rawTarget.substring(qIdx + 1) else ""

      when {
        path == "/" || path == "/index.html" -> {
          val err = parseQueryParam(query, "err")
          val errMsg = when (err) {
            "1" -> "Incorrect code. Check the 6-digit code on your phone and try again."
            "locked" -> "Too many incorrect attempts. Stop and restart the share on your phone."
            else -> null
          }
          val html = buildUnlockPage(errMsg)
          sendTextResponse(out, 200, "OK", "text/html; charset=utf-8", html, headOnly = method == "HEAD")
        }

        path == "/unlock" -> {
          if (session.failedUnlockAttempts.get() >= MAX_UNLOCK_ATTEMPTS) {
            sendRedirect(out, "/?err=locked")
            return
          }
          val submitted = (parseQueryParam(query, "code") ?: "").replace(Regex("\\s+"), "")
          val a = submitted.toByteArray(Charsets.UTF_8)
          val b = session.code.toByteArray(Charsets.UTF_8)
          if (a.isNotEmpty() && MessageDigest.isEqual(a, b)) {
            session.failedUnlockAttempts.set(0)
            sendRedirect(out, "/s/${session.token}")
          } else {
            session.failedUnlockAttempts.incrementAndGet()
            sendRedirect(out, "/?err=1")
          }
        }

        path == "/s/${session.token}" || path == "/s/${session.token}/" -> {
          val html = buildFilesPage(session)
          sendTextResponse(out, 200, "OK", "text/html; charset=utf-8", html, headOnly = method == "HEAD")
        }

        path.startsWith("/s/${session.token}/file/") -> {
          val idxStr = path.removePrefix("/s/${session.token}/file/").trimEnd('/')
          val idx = idxStr.toIntOrNull()
          if (idx == null || idx !in session.items.indices) {
            sendTextResponse(out, 404, "Not Found", "text/plain; charset=utf-8", "File not found")
            return
          }
          serveItem(out, session.items[idx], session.masterKeyBytes, headOnly = method == "HEAD")
        }

        else -> {
          sendTextResponse(
            out,
            404,
            "Not Found",
            "text/html; charset=utf-8",
            buildStatusPage("Link Not Found", "Check the link on your phone or open the base address and enter the 6-digit code."),
            headOnly = method == "HEAD"
          )
        }
      }
    } catch (_: Exception) {
      // Client disconnected or network interrupted
    } finally {
      try {
        socket.close()
      } catch (_: Exception) {
      }
    }
  }

  private fun serveItem(out: OutputStream, item: SharedItem, masterKeyBytes: ByteArray?, headOnly: Boolean) {
    if (item.kind == "note") {
      val contentBytes = (item.textContent ?: "").toByteArray(Charsets.UTF_8)
      val baseName = if (item.name.endsWith(".txt", ignoreCase = true)) item.name else "${item.name}.txt"
      sendDownloadHeaders(out, 200, "OK", "text/plain; charset=utf-8", contentBytes.size.toLong(), baseName)
      if (!headOnly) {
        out.write(contentBytes)
        out.flush()
      }
      return
    }

    val filePath = item.path
    if (filePath == null) {
      sendTextResponse(out, 404, "Not Found", "text/plain; charset=utf-8", "File unavailable")
      return
    }
    val file = File(filePath)
    if (!file.exists() || !file.isFile) {
      sendTextResponse(out, 404, "Not Found", "text/plain; charset=utf-8", "File missing")
      return
    }

    val encrypted = isEncryptedVaultFile(file)
    val contentLength = if (encrypted) (file.length() - MIN_ENCRYPTED_LEN).coerceAtLeast(0L) else file.length()
    sendDownloadHeaders(out, 200, "OK", item.mime, contentLength, item.name)
    if (headOnly) return

    val buf = ByteArray(STREAM_BUFFER_SIZE)
    FileInputStream(file).use { input ->
      if (!encrypted) {
        while (true) {
          val n = input.read(buf)
          if (n <= 0) break
          out.write(buf, 0, n)
        }
      } else {
        val keyBytes = masterKeyBytes ?: throw IllegalStateException("Missing master key")
        val header = ByteArray(FILE_HEADER_LEN)
        var readHeader = 0
        while (readHeader < FILE_HEADER_LEN) {
          val n = input.read(header, readHeader, FILE_HEADER_LEN - readHeader)
          if (n <= 0) throw IllegalStateException("Truncated encrypted file")
          readHeader += n
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
          Cipher.DECRYPT_MODE,
          SecretKeySpec(keyBytes, "AES"),
          GCMParameterSpec(128, header, 4, 12)
        )
        cipher.updateAAD(FILE_AAD)

        while (true) {
          val n = input.read(buf)
          if (n <= 0) break
          val plain = cipher.update(buf, 0, n)
          if (plain != null && plain.isNotEmpty()) {
            out.write(plain)
          }
        }
        val tail = cipher.doFinal()
        if (tail != null && tail.isNotEmpty()) {
          out.write(tail)
        }
      }
      out.flush()
    }
  }

  private fun sendDownloadHeaders(
    out: OutputStream,
    status: Int,
    reason: String,
    contentType: String,
    contentLength: Long,
    filename: String
  ) {
    val asciiName = sanitizeAsciiFilename(filename)
    val utf8Name = URLEncoder.encode(filename, "UTF-8").replace("+", "%20")
    val headers = buildString {
      append("HTTP/1.1 $status $reason\r\n")
      append("Content-Type: $contentType\r\n")
      append("Content-Length: $contentLength\r\n")
      append("Accept-Ranges: none\r\n")
      append("Cache-Control: no-store\r\n")
      append("Content-Disposition: attachment; filename=\"$asciiName\"; filename*=UTF-8''$utf8Name\r\n")
      append("Connection: close\r\n\r\n")
    }
    out.write(headers.toByteArray(Charsets.US_ASCII))
    out.flush()
  }

  private fun sendTextResponse(
    out: OutputStream,
    status: Int,
    reason: String,
    contentType: String,
    body: String,
    headOnly: Boolean = false
  ) {
    val bytes = body.toByteArray(Charsets.UTF_8)
    val headers = buildString {
      append("HTTP/1.1 $status $reason\r\n")
      append("Content-Type: $contentType\r\n")
      append("Content-Length: ${bytes.size}\r\n")
      append("Cache-Control: no-store\r\n")
      append("Connection: close\r\n\r\n")
    }
    out.write(headers.toByteArray(Charsets.US_ASCII))
    if (!headOnly) {
      out.write(bytes)
    }
    out.flush()
  }

  private fun sendRedirect(out: OutputStream, location: String) {
    val headers = buildString {
      append("HTTP/1.1 302 Found\r\n")
      append("Location: $location\r\n")
      append("Content-Length: 0\r\n")
      append("Cache-Control: no-store\r\n")
      append("Connection: close\r\n\r\n")
    }
    out.write(headers.toByteArray(Charsets.US_ASCII))
    out.flush()
  }

  private fun readLineCrlf(input: BufferedInputStream, maxLen: Int): String? {
    val bytes = ArrayList<Byte>(128)
    while (bytes.size < maxLen) {
      val b = input.read()
      if (b == -1) {
        return if (bytes.isEmpty()) null else String(bytes.toByteArray(), Charsets.ISO_8859_1)
      }
      if (b == '\n'.code) break
      if (b != '\r'.code) bytes.add(b.toByte())
    }
    return String(bytes.toByteArray(), Charsets.ISO_8859_1)
  }

  private fun parseQueryParam(query: String, key: String): String? {
    if (query.isEmpty()) return null
    for (pair in query.split('&')) {
      val eq = pair.indexOf('=')
      val k = if (eq >= 0) pair.substring(0, eq) else pair
      if (k == key) {
        val v = if (eq >= 0) pair.substring(eq + 1) else ""
        return try {
          URLDecoder.decode(v, "UTF-8")
        } catch (_: Exception) {
          v
        }
      }
    }
    return null
  }

  private fun isEncryptedVaultFile(file: File): Boolean {
    if (file.length() < MIN_ENCRYPTED_LEN) return false
    val magic = ByteArray(4)
    FileInputStream(file).use { input ->
      if (input.read(magic) != 4) return false
    }
    return magic.contentEquals(FILE_MAGIC)
  }

  private fun generateToken(): String {
    val bytes = ByteArray(12)
    random.nextBytes(bytes)
    return bytes.joinToString("") { "%02x".format(it) }
  }

  private fun findLanIpAddress(): String? {
    val candidates = ArrayList<Pair<Int, String>>()
    try {
      val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
      while (interfaces.hasMoreElements()) {
        val iface = interfaces.nextElement()
        if (!iface.isUp || iface.isLoopback || iface.isPointToPoint) continue
        val name = iface.name.lowercase()
        if (
          name.startsWith("rmnet") ||
          name.startsWith("ccmni") ||
          name.startsWith("tun") ||
          name.startsWith("ppp") ||
          name.startsWith("dummy") ||
          name.startsWith("pdp")
        ) {
          continue
        }
        val ifaceScore = when {
          name.startsWith("wlan") || name.startsWith("ap") || name.startsWith("swlan") -> 30
          name.startsWith("eth") || name.startsWith("en") || name.startsWith("rndis") || name.startsWith("usb") -> 20
          else -> 10
        }
        val addrs = iface.inetAddresses
        while (addrs.hasMoreElements()) {
          val addr = addrs.nextElement()
          if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
            val host = addr.hostAddress ?: continue
            val siteScore = if (addr.isSiteLocalAddress) 100 else 0
            candidates.add((ifaceScore + siteScore) to host)
          }
        }
      }
    } catch (_: Exception) {
      return null
    }
    return candidates.maxByOrNull { it.first }?.second
  }

  private fun sanitizeAsciiFilename(name: String): String {
    val cleaned = name.replace(Regex("[\\r\\n\"\\\\]"), "_").trim()
    val ascii = cleaned.replace(Regex("[^\\x20-\\x7E]"), "_")
    return ascii.ifEmpty { "download" }
  }

  private fun escapeHtml(s: String): String {
    return buildString(s.length) {
      for (c in s) {
        when (c) {
          '&' -> append("&amp;")
          '<' -> append("&lt;")
          '>' -> append("&gt;")
          '"' -> append("&quot;")
          '\'' -> append("&#39;")
          else -> append(c)
        }
      }
    }
  }

  private fun formatBytes(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024) return "%.1f KB".format(kb)
    val mb = kb / 1024.0
    if (mb < 1024) return "%.1f MB".format(mb)
    val gb = mb / 1024.0
    return "%.2f GB".format(gb)
  }

  private fun buildStatusPage(title: String, message: String): String {
    return """<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>${escapeHtml(title)} · DocVault</title>
<style>
*{box-sizing:border-box;margin:0;padding:0}
body{font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,sans-serif;background:#f5f5f2;color:#1f2328;min-height:100vh;padding:24px}
.wrap{max-width:520px;margin:40px auto;background:#fff;border-radius:16px;padding:28px;border:1px solid #e6e2dc;box-shadow:0 2px 10px rgba(0,0,0,.06)}
h1{color:#7A1F35;font-size:22px;margin-bottom:10px}
p{color:#555;line-height:1.5}
</style>
</head>
<body>
<div class="wrap">
<h1>${escapeHtml(title)}</h1>
<p>${escapeHtml(message)}</p>
</div>
</body>
</html>"""
  }

  private fun buildUnlockPage(errMsg: String?): String {
    val errHtml = if (errMsg != null) """<div class="err">${escapeHtml(errMsg)}</div>""" else ""
    return """<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>DocVault Local Share</title>
<style>
*{box-sizing:border-box;margin:0;padding:0}
body{font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,sans-serif;background:#f5f5f2;color:#1f2328;min-height:100vh;padding:24px}
.wrap{max-width:460px;margin:32px auto}
.brand{color:#7A1F35;font-size:24px;font-weight:700;margin-bottom:6px}
.sub{color:#666;font-size:14px;margin-bottom:20px}
.card{background:#fff;border-radius:16px;padding:24px;border:1px solid #e6e2dc;box-shadow:0 2px 10px rgba(0,0,0,.06)}
label{display:block;font-weight:600;font-size:14px;margin-bottom:8px}
input{width:100%;padding:12px 14px;border:1.5px solid #d5d0c8;border-radius:10px;font-size:22px;letter-spacing:4px;text-align:center;margin-bottom:14px}
input:focus{outline:none;border-color:#7A1F35}
button{width:100%;padding:13px;background:#7A1F35;color:#fff;border:none;border-radius:10px;font-size:16px;font-weight:600;cursor:pointer}
button:hover{background:#66182b}
.err{background:#ffebee;color:#c62828;padding:10px 12px;border-radius:8px;font-size:13px;margin-bottom:14px}
</style>
</head>
<body>
<div class="wrap">
<div class="brand">DocVault Local Share</div>
<p class="sub">Enter the 6-digit code shown on your phone to access the shared files.</p>
<div class="card">
$errHtml
<form action="/unlock" method="get">
<label for="code">6-digit code</label>
<input id="code" name="code" type="text" inputmode="numeric" autocomplete="off" placeholder="123456" maxlength="10" autofocus required>
<button type="submit">Access Files</button>
</form>
</div>
</div>
</body>
</html>"""
  }

  private fun buildFilesPage(session: ActiveSession): String {
    val totalBytes = session.items.sumOf { it.size }
    val fileCount = session.items.count { it.kind == "file" }
    val remainingSec = ((session.expiresAt - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L)

    val rowsHtml = buildString {
      session.items.forEachIndexed { i, item ->
        val downloadUrl = "/s/${session.token}/file/$i"
        if (item.kind == "note") {
          val noteText = escapeHtml(item.textContent ?: "")
          append(
            """<div class="item note-item">
<div class="item-top">
<div class="icon">📝</div>
<div class="meta">
<div class="name">${escapeHtml(item.name)}</div>
<div class="size">Note · ${formatBytes(item.size)}</div>
</div>
<div class="actions">
<button type="button" class="btn-sec" onclick="copyNote($i,this)">Copy</button>
<a class="btn" href="$downloadUrl" download>Download .txt</a>
</div>
</div>
<pre class="note-body" id="note-$i">$noteText</pre>
</div>"""
          )
        } else {
          append(
            """<div class="item">
<div class="icon">📄</div>
<div class="meta">
<div class="name">${escapeHtml(item.name)}</div>
<div class="size">${formatBytes(item.size)}</div>
</div>
<a class="btn dl-link" href="$downloadUrl" download>Download</a>
</div>"""
          )
        }
      }
    }

    val downloadAllBtn = if (fileCount > 1) {
      """<button type="button" class="btn-all" onclick="downloadAll()">Download All Files ($fileCount)</button>"""
    } else {
      ""
    }

    return """<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>DocVault Shared Files</title>
<style>
*{box-sizing:border-box;margin:0;padding:0}
body{font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,sans-serif;background:#f5f5f2;color:#1f2328;min-height:100vh;padding:24px}
.wrap{max-width:680px;margin:0 auto}
.header{display:flex;flex-wrap:wrap;justify-content:space-between;align-items:flex-end;gap:12px;margin-bottom:18px}
h1{color:#7A1F35;font-size:24px}
.sub{color:#555;font-size:14px;margin-top:4px}
.badge{background:#E6F4EA;color:#2F5D4A;padding:6px 12px;border-radius:999px;font-size:13px;font-weight:600}
.card{background:#fff;border-radius:16px;padding:18px;border:1px solid #e6e2dc;box-shadow:0 2px 10px rgba(0,0,0,.06)}
.toolbar{display:flex;justify-content:space-between;align-items:center;gap:12px;margin-bottom:14px;flex-wrap:wrap}
.summary{font-size:14px;color:#555}
.btn-all{background:#7A1F35;color:#fff;border:none;border-radius:10px;padding:10px 16px;font-size:14px;font-weight:600;cursor:pointer}
.btn-all:hover{background:#66182b}
.list{display:flex;flex-direction:column;gap:10px}
.item{display:flex;align-items:center;gap:12px;padding:12px;border:1px solid #ece8e1;border-radius:12px;background:#fcfbf9}
.note-item{flex-direction:column;align-items:stretch}
.item-top{display:flex;align-items:center;gap:12px}
.icon{width:40px;height:40px;border-radius:10px;background:#f7eef0;display:flex;align-items:center;justify-content:center;font-size:18px;flex-shrink:0}
.meta{flex:1;min-width:0}
.name{font-weight:600;font-size:15px;word-break:break-word}
.size{color:#666;font-size:13px;margin-top:2px}
.actions{display:flex;gap:8px;flex-shrink:0}
.btn{background:#2F5D4A;color:#fff;padding:9px 14px;border-radius:9px;text-decoration:none;font-size:14px;font-weight:600;white-space:nowrap;flex-shrink:0}
.btn:hover{background:#244a3a}
.btn-sec{background:#f0ede7;color:#1f2328;border:none;padding:9px 12px;border-radius:9px;font-size:14px;font-weight:600;cursor:pointer}
.note-body{background:#fff;border:1px solid #ece8e1;border-radius:8px;padding:10px 12px;font-family:inherit;white-space:pre-wrap;word-break:break-word;font-size:14px;line-height:1.5;max-height:260px;overflow:auto}
</style>
</head>
<body>
<div class="wrap">
<div class="header">
<div>
<h1>DocVault Local Share</h1>
<div class="sub">Direct transfer over your local network · no size limit</div>
</div>
<div class="badge" id="timer">Active</div>
</div>
<div class="card">
<div class="toolbar">
<div class="summary">${session.items.size} item${if (session.items.size == 1) "" else "s"} · ${formatBytes(totalBytes)}</div>
$downloadAllBtn
</div>
<div class="list">
$rowsHtml
</div>
</div>
</div>
<script>
let left=$remainingSec;
function tick(){
const el=document.getElementById('timer');
if(left<=0){el.textContent='Expired';return;}
const m=Math.floor(left/60),s=String(left%60).padStart(2,'0');
el.textContent='Expires in '+m+':'+s;
left--;
}
tick();
setInterval(tick,1000);
function downloadAll(){
const links=Array.from(document.querySelectorAll('a.dl-link'));
links.forEach((a,i)=>setTimeout(()=>{const tmp=document.createElement('a');tmp.href=a.href;tmp.download='';document.body.appendChild(tmp);tmp.click();tmp.remove();},i*350));
}
function copyNote(i,btn){
const txt=document.getElementById('note-'+i).textContent;
const done=()=>{btn.textContent='Copied!';setTimeout(()=>btn.textContent='Copy',1500);};
if(navigator.clipboard&&navigator.clipboard.writeText){navigator.clipboard.writeText(txt).then(done).catch(()=>fallbackCopy(txt,done));}
else{fallbackCopy(txt,done);}
}
function fallbackCopy(txt,done){
const ta=document.createElement('textarea');ta.value=txt;ta.style.position='fixed';ta.style.opacity='0';document.body.appendChild(ta);ta.select();try{document.execCommand('copy');done();}finally{ta.remove();}
}
</script>
</body>
</html>"""
  }
}
