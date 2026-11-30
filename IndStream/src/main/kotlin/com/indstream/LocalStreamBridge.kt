package com.indstream

import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/**
 * Loopback HTTP bridge for providers that need custom headers or rewrite signed URLs.
 * It serves HLS/DASH manifests with every child URI routed back through this server, and
 * proxies media ranges so the player sees one stable local URL.
 */
object LocalStreamBridge {
    private const val HOST = "127.0.0.1"
    private const val MAX_ENTRIES = 2048
    private const val CONNECT_TIMEOUT_SEC = 12L
    private const val READ_TIMEOUT_SEC = 30L

    private val client = OkHttpClient.Builder()
        .connectTimeout(CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
        .readTimeout(READ_TIMEOUT_SEC, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private data class Source(
        val url: String,
        val headers: Map<String, String>,
        val manifest: Boolean,
        val xorKey: ByteArray?,
    )

    private val entries = ConcurrentHashMap<String, Source>()
    private val serverLock = Any()

    @Volatile private var server: ServerSocket? = null
    @Volatile private var port: Int = -1

    fun shouldBridge(
        url: String?,
        headers: Map<String, String> = emptyMap(),
        manifest: Boolean = false,
        obfuscationKey: String? = null,
        required: Boolean = false,
    ): Boolean {
        val text = url?.trim().orEmpty()
        if (!text.startsWith("http://", true) && !text.startsWith("https://", true)) return false
        if (text.contains("127.0.0.1", true) || text.contains("localhost", true)) return false
        if (required || !obfuscationKey.isNullOrBlank()) return true
        val hasAuthHeader = headers.any { (k, v) ->
            v.isNotBlank() && !k.equals("User-Agent", true) &&
                (k.equals("Cookie", true) || k.equals("Authorization", true))
        }
        if (hasAuthHeader) return true
        val signed = Regex("""[?&](sign|signature|token|expires|key|hdnts|auth)=[^&]+""").containsMatchIn(text)
        if (!manifest && signed && headers.any { (k, v) -> !k.equals("User-Agent", true) && v.isNotBlank() }) {
            return true
        }
        val adaptive = manifest || text.contains(".m3u8", true) ||
            text.contains(".mpd", true) || text.contains("/hls/", true)
        return adaptive && (text.contains("workers.dev", true) ||
            text.contains("hlsfasthub", true) ||
            text.contains("busycdn.instadl", true) ||
            text.contains("instadl.", true) ||
            text.contains("drivebot.sbs", true))
    }

    fun prewarm() {
        ensureServer()
    }

    fun register(
        url: String,
        headers: Map<String, String>,
        manifest: Boolean,
        obfuscationKey: String? = null,
    ): String? {
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) return null
        val key = keyOf(url, manifest, obfuscationKey)
        entries[key] = Source(url, headers.filterValues { it.isNotBlank() }, manifest, xorKeyOf(obfuscationKey))
        trim()
        val bound = ensureServer() ?: return null
        return "http://$HOST:$bound/${if (manifest) "m" else "r"}/$key"
    }

    private fun registerChild(
        url: String,
        headers: Map<String, String>,
        manifest: Boolean,
        obfuscationKey: String?,
    ): String? {
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) return null
        val key = keyOf(url, manifest, obfuscationKey)
        entries[key] = Source(url, headers.filterValues { it.isNotBlank() }, manifest, xorKeyOf(obfuscationKey))
        val bound = port.takeIf { it > 0 } ?: return null
        return "http://$HOST:$bound/${if (manifest) "m" else "r"}/$key"
    }

    private fun xorKeyOf(raw: String?): ByteArray? =
        raw?.takeIf { it.isNotBlank() }
            ?.let { runCatching { android.util.Base64.decode(it, android.util.Base64.DEFAULT) }.getOrNull() }
            ?.takeIf { it.isNotEmpty() }

    private fun keyOf(url: String, manifest: Boolean, obfuscationKey: String?): String {
        val suffix = if (manifest) "|m" else "|r"
        return Integer.toHexString((url + suffix + obfuscationKey.orEmpty()).hashCode())
    }

    private fun looksLikeManifest(url: String): Boolean {
        val clean = url.substringBefore('?').substringBefore('#').lowercase()
        if (clean.contains(".m3u8") || clean.contains(".mpd") || clean.endsWith(".txt")) return true
        if (clean.contains("/api/stream/")) return !clean.substringAfterLast('/').contains('.')
        // Some mirrors serve HLS variants from token paths without an extension.
        return clean.contains("/m/") ||
            (clean.contains("/hls/") && !clean.substringAfterLast('/').contains('.'))
    }

    private fun trim() {
        if (entries.size <= MAX_ENTRIES) return
        val keys = entries.keys.toList()
        keys.take((keys.size - MAX_ENTRIES).coerceAtLeast(1)).forEach { entries.remove(it) }
    }

    private fun ensureServer(): Int? {
        port.takeIf { it > 0 }?.let { return it }
        return synchronized(serverLock) {
            port.takeIf { it > 0 }?.let { return@synchronized it }
            val socket = runCatching { ServerSocket(0, 32, InetAddress.getByName(HOST)) }.getOrNull()
                ?: return@synchronized null
            server = socket
            port = socket.localPort
            Thread({ acceptLoop(socket) }, "indstream-local-bridge").apply { isDaemon = true }.start()
            socket.localPort
        }
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (!socket.isClosed) {
            val clientSocket = runCatching { socket.accept() }.getOrNull() ?: continue
            Thread({ serve(clientSocket) }, "indstream-local-bridge-client").apply { isDaemon = true }.start()
        }
    }

    private fun serve(clientSocket: Socket) {
        try {
            clientSocket.soTimeout = 12_000
            val reader = BufferedReader(InputStreamReader(clientSocket.getInputStream(), StandardCharsets.US_ASCII))
            val requestLine = reader.readLine().orEmpty()
            if (requestLine.isBlank()) return
            val method = requestLine.substringBefore(' ')
            val path = requestLine.split(' ').getOrNull(1)?.substringBefore('?')?.trim('/').orEmpty()
            var range: String? = null
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                if (line.startsWith("Range:", true)) range = line.substringAfter(':').trim()
            }
            val parts = path.split('/')
            if (parts.size < 2) { writeEmpty(clientSocket, "404 Not Found"); return }
            val key = parts[1]
            val source = entries[key] ?: run { writeEmpty(clientSocket, "404 Not Found"); return }
            if (parts[0] == "m" || source.manifest) serveManifest(clientSocket, source, method)
            else serveMedia(clientSocket, source, method, range)
        } catch (_: Throwable) {
            Unit
        } finally {
            runCatching { clientSocket.close() }
        }
    }

    private fun serveManifest(clientSocket: Socket, source: Source, method: String) {
        val result = runCatching {
            val request = request(source.url, source.headers, null)
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val raw = response.body.bytes()
                val bytes = source.xorKey?.let { key ->
                    val trimmed = String(raw, StandardCharsets.US_ASCII).trim()
                    if (trimmed.startsWith("#EXTM3U") || trimmed.startsWith("<MPD")) {
                        raw
                    } else {
                        runCatching { android.util.Base64.decode(trimmed, android.util.Base64.DEFAULT) }
                            .getOrNull()?.let { xor(it, key) } ?: raw
                    }
                } ?: raw
                val text = bytes.toString(StandardCharsets.UTF_8)
                val base = response.request.url.toString()
                val rewritten = when {
                    text.contains("#EXTM3U", true) -> rewriteHls(text, base, source.headers, source.xorKey)
                    text.contains("<MPD", true) -> rewriteDash(text, base, source.headers, source.xorKey)
                    else -> null
                }
                rewritten
            }
        }.getOrNull() ?: run { writeEmpty(clientSocket, "502 Bad Gateway"); return }
        val bytes = result.toByteArray(StandardCharsets.UTF_8)
        val type = if (result.contains("#EXTM3U", true)) "application/vnd.apple.mpegurl" else "application/dash+xml"
        val out = clientSocket.getOutputStream()
        val head = "HTTP/1.1 200 OK\r\nContent-Type: $type\r\nContent-Length: ${bytes.size}\r\n" +
            "Access-Control-Allow-Origin: *\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"
        out.write(head.toByteArray(StandardCharsets.US_ASCII))
        if (!method.equals("HEAD", true)) out.write(bytes)
        out.flush()
    }

    private fun serveMedia(clientSocket: Socket, source: Source, method: String, range: String?) {
        val request = request(source.url, source.headers, range)
        client.newCall(request).execute().use { response ->
            val out = clientSocket.getOutputStream()
            val status = when {
                response.code == 206 -> "206 Partial Content"
                response.isSuccessful -> "200 OK"
                else -> "${response.code} ${response.message.ifBlank { "Upstream Error" }}"
            }
            val length = response.body.contentLength()
            val contentType = mediaContentType(response, source.url)
            val head = buildString {
                append("HTTP/1.1 ").append(status).append("\r\n")
                append("Content-Type: ").append(contentType).append("\r\n")
                if (length >= 0) append("Content-Length: ").append(length).append("\r\n")
                response.header("Content-Range")?.let { append("Content-Range: ").append(it).append("\r\n") }
                append("Accept-Ranges: bytes\r\n")
                append("Access-Control-Allow-Origin: *\r\n")
                append("Cache-Control: no-store\r\nConnection: close\r\n\r\n")
            }
            out.write(head.toByteArray(StandardCharsets.US_ASCII))
            if (!method.equals("HEAD", true)) {
                response.body.byteStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        out.write(buffer, 0, read)
                    }
                }
            }
            out.flush()
        }
    }

    private fun mediaContentType(response: Response, sourceUrl: String): String {
        val head = runCatching { response.peekBody(16).bytes() }.getOrDefault(ByteArray(0))
        return mediaContentType(head, response.header("Content-Type"), sourceUrl)
    }

    internal fun mediaContentType(head: ByteArray, declared: String?, sourceUrl: String): String {
        val sniffed = when {
            head.isNotEmpty() && head[0] == 0x47.toByte() -> "video/mp2t"
            head.size >= 8 && String(head, 4, 4, Charsets.ISO_8859_1) == "ftyp" -> "video/mp4"
            head.size >= 4 && head[0] == 0x1A.toByte() && head[1] == 0x45.toByte() &&
                head[2] == 0xDF.toByte() && head[3] == 0xA3.toByte() -> "video/webm"
            else -> null
        }
        if (sniffed != null) return sniffed
        val type = declared.orEmpty().lowercase()
        if (type.startsWith("video/") || type.startsWith("audio/") ||
            type.contains("mp4") || type.contains("mpegurl") || type == "application/octet-stream"
        ) return type
        return when {
            sourceUrl.contains(".m3u8", true) -> "application/vnd.apple.mpegurl"
            sourceUrl.contains(".mpd", true) -> "application/dash+xml"
            sourceUrl.contains(".mp4", true) -> "video/mp4"
            sourceUrl.contains(".webm", true) -> "video/webm"
            sourceUrl.contains(".mkv", true) -> "video/x-matroska"
            sourceUrl.contains(".css", true) -> "video/mp2t"
            else -> "application/octet-stream"
        }
    }

    private fun request(url: String, headers: Map<String, String>, range: String?): Request =
        Request.Builder().url(url).apply {
            if (headers.keys.none { it.equals("User-Agent", true) }) header("User-Agent", HttpKit.userAgent)
            headers.forEach { (key, value) -> if (key.isNotBlank() && value.isNotBlank()) header(key, value) }
            header("Accept-Encoding", "identity")
            if (!range.isNullOrBlank()) header("Range", range)
        }.build()

    private fun xor(bytes: ByteArray, key: ByteArray): ByteArray {
        if (key.isEmpty()) return bytes
        return ByteArray(bytes.size) { i -> (bytes[i].toInt() xor key[i % key.size].toInt()).toByte() }
    }

    private fun rewriteHls(
        text: String,
        base: String,
        headers: Map<String, String>,
        xorKey: ByteArray?,
    ): String =
        text.lineSequence().joinToString("\n") { raw ->
            val line = raw.trimEnd('\r')
            val trimmed = line.trim()
            when {
                trimmed.isEmpty() -> line
                trimmed.startsWith("#") -> rewriteTag(line, base, headers, xorKey)
                else -> {
                    val child = ManifestKit.resolveUrl(base, trimmed)
                    registerChild(child, headers, looksLikeManifest(child), xorKeyBase64(xorKey)) ?: trimmed
                }
            }
        }

    private fun rewriteDash(
        text: String,
        base: String,
        headers: Map<String, String>,
        xorKey: ByteArray?,
    ): String =
        text.replace(Regex("""\b(media|initialization|sourceURL|href)="([^"]+)"""")) { match ->
            val child = ManifestKit.resolveUrl(base, match.groupValues[2])
            val local = registerChild(child, headers, looksLikeManifest(child), xorKeyBase64(xorKey))
            if (local == null) match.value else "${match.groupValues[1]}=\"$local\""
        }.replace(Regex("""<BaseURL>([^<]+)</BaseURL>""")) { match ->
            val child = ManifestKit.resolveUrl(base, match.groupValues[1])
            val local = registerChild(child, headers, looksLikeManifest(child), xorKeyBase64(xorKey))
            if (local == null) match.value else "<BaseURL>$local</BaseURL>"
        }

    private fun rewriteTag(
        line: String,
        base: String,
        headers: Map<String, String>,
        xorKey: ByteArray?,
    ): String =
        Regex("""(\bURI=")([^"]+)(")""", RegexOption.IGNORE_CASE).replace(line) { match ->
            val child = ManifestKit.resolveUrl(base, match.groupValues[2])
            val local = registerChild(child, headers, looksLikeManifest(child), xorKeyBase64(xorKey))
            if (local == null) match.value else match.groupValues[1] + local + match.groupValues[3]
        }

    private fun xorKeyBase64(key: ByteArray?): String? =
        key?.let { android.util.Base64.encodeToString(it, android.util.Base64.NO_WRAP) }

    private fun writeEmpty(clientSocket: Socket, status: String) {
        runCatching {
            clientSocket.getOutputStream().write(
                "HTTP/1.1 $status\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    .toByteArray(StandardCharsets.US_ASCII),
            )
        }
    }
}
