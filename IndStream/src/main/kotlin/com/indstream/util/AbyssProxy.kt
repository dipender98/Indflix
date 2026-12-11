package com.indstream.util

import com.indstream.Config

import com.lagradost.cloudstream3.app
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

import com.indstream.util.Base64Kit
import com.indstream.util.PlaybackHeaders

object AbyssProxy {
    private const val HOST = "127.0.0.1"
    private const val CHUNK = 0x200000L
    private const val PIPE_BUFFER = 64 * 1024
    private const val CDN_SUFFIX = "sssrr.org"
    private const val MAX_ENTRIES = 128
    private const val MAX_RESOLVED = 64
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/138.0.0.0 Safari/537.36"
    private const val REFERER = "https://abyssplayer.com/"
    private const val ORIGIN = "https://abyssplayer.com"
    private val DATAS = Regex("""(?:const|let|var)\s+datas\s*=\s*(["'])(.*?)\1""", RegexOption.DOT_MATCHES_ALL)
    private val LANGUAGES = Regex(
        """\b(Hindi|English|Tamil|Telugu|Malayalam|Kannada|Bengali|Marathi|Punjabi|Gujarati|Urdu|Japanese|Korean|Chinese|Spanish|French|Arabic)\b""",
        RegexOption.IGNORE_CASE,
    )

    data class Stream(
        val url: String,
        val height: Int,
        val codec: String = "",
        val audioLabel: String = "",
    )

    internal data class Source(
        val height: Int,
        val resId: Int,
        val size: Long,
        val codec: String,
        val domain: String,
        val md5Id: Long,
        val referer: String = REFERER,
        val origin: String = ORIGIN,
        val audioLabel: String = "",
    ) {
        val key: String = "$md5Id|$domain|$resId|$size|$codec|$referer|$origin|$audioLabel"
    }

    private val sources = ConcurrentHashMap<String, Source>()
    private val resolved = object : LinkedHashMap<String, List<Stream>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<Stream>>?): Boolean =
            size > MAX_RESOLVED
    }
    private val cacheLock = Any()
    private val serverLock = Any()

    @Volatile
    private var server: ServerSocket? = null
    @Volatile
    private var port: Int = -1

    private val client: OkHttpClient by lazy {
        app.baseClient.newBuilder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    /** No call timeout: a single player range can legitimately stream for minutes. */
    private val streamClient: OkHttpClient by lazy {
        client.newBuilder()
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.MILLISECONDS)
            .build()
    }

    suspend fun resolveAll(embedUrl: String): List<Stream> = withContext(Dispatchers.IO) {
        synchronized(cacheLock) { resolved[embedUrl] }?.let { return@withContext it }
        val page = listOf(pageHeaders(), pageHeaders(embedUrl)).firstNotNullOfOrNull { headers ->
            fetchPage(embedUrl, headers)
        } ?: return@withContext emptyList()
        val encrypted = DATAS.find(page)?.groupValues?.get(2) ?: return@withContext emptyList()
        val title = pageTitle(page)
        val titleAudio = audioFromTitle(title)
        val candidates = parseSources(encrypted, heightHintOf(title)).map {
            if (it.audioLabel.isBlank()) it.copy(audioLabel = titleAudio) else it
        }
        if (candidates.isEmpty()) return@withContext emptyList()
        val embedOrigin = PlaybackHeaders.originOf(embedUrl)
        val playable = coroutineScope {
            candidates.map { source ->
                async { probeWithFallback(source, embedOrigin) }
            }.awaitAll()
        }
        val out = playable.mapNotNull { source ->
            source ?: return@mapNotNull null
            val local = register(source) ?: return@mapNotNull null
            Stream(local, source.height, source.codec, source.audioLabel)
        }
        if (out.isNotEmpty()) synchronized(cacheLock) { resolved[embedUrl] = out }
        out
    }

    suspend fun resolve(embedUrl: String): Stream? =
        resolveAll(embedUrl).maxByOrNull { it.height }

    private suspend fun probeWithFallback(source: Source, embedOrigin: String?): Source? {
        if (probeChunk(source)) return source
        val origin = embedOrigin ?: return null
        val alt = source.copy(referer = "$origin/", origin = origin)
        return alt.takeIf { it != source && probeChunk(it) }
    }

    private suspend fun fetchPage(url: String, headers: Map<String, String>): String? =
        withTimeoutOrNull(15_000L) {
            runCatching { app.get(url, timeout = 15, headers = headers).text }.getOrNull()
        }

    internal fun parseSources(encoded: String, heightHint: Int = 0): List<Source> = runCatching {
        val root = JSONObject(String(Base64Kit.decode(encoded), StandardCharsets.ISO_8859_1))
        val slug = root.getString("slug")
        val md5Id = root.getLong("md5_id")
        val userId = root.getLong("user_id")
        val encrypted = root.getString("media").toByteArray(StandardCharsets.ISO_8859_1)
        val key = md5Hex("$userId:$slug:$md5Id").toByteArray(StandardCharsets.UTF_8)
        val media = JSONObject(String(aesCtr(Cipher.DECRYPT_MODE, key, encrypted), StandardCharsets.UTF_8))
        val mp4 = media.getJSONObject("mp4")
        val domains = mp4.optJSONArray("domains")?.let { array ->
            (0 until array.length()).map { array.getString(it) }
        }.orEmpty()
        val entries = mp4.optJSONArray("sources") ?: JSONArray().put(mp4)
        val byHeight = LinkedHashMap<Int, Source>()
        for (i in 0 until entries.length()) {
            val entry = entries.optJSONObject(i) ?: continue
            if (!entry.optBoolean("status", true)) continue
            val size = entry.optLong("size", 0L)
            val resId = entry.optInt("res_id", 0)
            if (size <= 0L || resId <= 0) continue
            val label = entry.optString("label").ifBlank { entry.optString("type") }
            val height = Regex("""(\d{3,4})p""", RegexOption.IGNORE_CASE)
                .find(label)?.groupValues?.get(1)?.toIntOrNull()
                ?.takeIf { it > 0 } ?: entry.optInt("height", 0).takeIf { it > 0 } ?: heightHint
            if (height in 1 until Config.MIN_HEIGHT) continue
            val codec = entry.optString("codec")
            val sub = entry.optString("sub")
            val domain = domains.firstOrNull { sub.isNotBlank() && it.contains(sub, ignoreCase = true) }
                ?: domains.getOrNull((size % domains.size.coerceAtLeast(1)).toInt())
                ?: sub.takeIf { it.isNotBlank() }?.let { "$it.$CDN_SUFFIX" }
                ?: return@runCatching emptyList()
            val audio = listOf("audio", "lang", "language", "audio_lang", "audio_language")
                .firstNotNullOfOrNull { name ->
                    (entry.opt(name) as? String)?.trim()?.takeIf { it.isNotEmpty() && it.length <= 24 }
                }
                .orEmpty()
            val source = Source(height, resId, size, codec, domain, md5Id, audioLabel = audio)
            val current = byHeight[height]
            if (current == null || better(source, current)) byHeight[height] = source
        }
        byHeight.values.sortedByDescending { it.height }
    }.getOrDefault(emptyList())

    private fun pageTitle(page: String): String =
        Regex("""<title[^>]*>([\s\S]*?)</title>""", RegexOption.IGNORE_CASE)
            .find(page)?.groupValues?.get(1).orEmpty()

    private fun audioFromTitle(title: String): String {
        if (!Regex("""\b(dub|dubbed|dual|multi[\s-]?audio|audio)\b""", RegexOption.IGNORE_CASE).containsMatchIn(title)) {
            return ""
        }
        return LANGUAGES.findAll(title)
            .map { it.value.lowercase().replaceFirstChar { c -> c.uppercase() } }
            .distinct()
            .take(3)
            .joinToString(", ")
    }

    private fun better(candidate: Source, current: Source): Boolean =
        when {
            candidate.codec.equals("h264", true) != current.codec.equals("h264", true) ->
                candidate.codec.equals("h264", true)
            candidate.height != current.height -> candidate.height > current.height
            else -> candidate.size > current.size
        }

    private fun looksLikeMedia(data: ByteArray): Boolean {
        if (data.size >= 12 && String(data, 4, 4, StandardCharsets.ISO_8859_1) == "ftyp") return true
        return data.size >= 4 && data[0] == 0x1A.toByte() && data[1] == 0x45.toByte() &&
            data[2] == 0xDF.toByte() && data[3] == 0xA3.toByte()
    }

    private fun chunkSize(size: Long): Long = if (size > CHUNK) CHUNK else size

    private fun chunkUrl(source: Source, index: Long): String {
        val size = source.size
        val chunk = chunkSize(size)
        val path = "/mp4/${source.md5Id}/${source.resId}/$size/$chunk/$index"
        return "https://${source.domain}/sora/$size/${token(path, size)}"
    }

    private fun token(path: String, size: Long): String {
        val digits = size.toString().map { (it - '0').toByte() }.toByteArray()
        val key = md5Hex(digits).toByteArray(StandardCharsets.UTF_8)
        val encrypted = aesCtr(Cipher.ENCRYPT_MODE, key, path.toByteArray(StandardCharsets.UTF_8))
        val first = Base64Kit.encode(encrypted).trimEnd('=')
        return Base64Kit.encode(first.toByteArray(StandardCharsets.ISO_8859_1)).trimEnd('=')
    }

    internal fun tokenFor(path: String, size: Long): String = token(path, size)

    private fun md5Hex(value: String): String = md5Hex(value.toByteArray(StandardCharsets.UTF_8))

    private fun md5Hex(value: ByteArray): String =
        MessageDigest.getInstance("MD5").digest(value).joinToString("") { "%02x".format(it) }

    private fun aesCtr(mode: Int, key: ByteArray, data: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(mode, SecretKeySpec(key, "AES"), IvParameterSpec(key.copyOfRange(0, 16)))
        return cipher.doFinal(data)
    }

    private fun pageHeaders(embedUrl: String? = null): Map<String, String> {
        val origin = embedUrl?.let { PlaybackHeaders.originOf(it) } ?: ORIGIN
        return mapOf(
            "User-Agent" to UA,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Referer" to if (embedUrl == null) REFERER else "$origin/",
            "Origin" to origin,
        )
    }

    private fun mediaHeaders(source: Source): Map<String, String> = mapOf(
        "User-Agent" to UA,
        "Accept" to "*/*",
        "Referer" to source.referer,
        "Origin" to source.origin,
    )

    private fun probeChunk(source: Source): Boolean {
        val url = chunkUrl(source, 0)
        repeat(2) {
            val ok = runCatching {
                val request = Request.Builder().url(url).apply {
                    mediaHeaders(source).forEach { (key, value) -> header(key, value) }
                    header("Accept-Encoding", "identity")
                    header("Range", "bytes=0-11")
                }.build()
                client.newCall(request).execute().use { response ->
                    response.isSuccessful && looksLikeMedia(response.body.bytes())
                }
            }.getOrDefault(false)
            if (ok) return true
        }
        return false
    }

    private fun register(source: Source): String? {
        val bound = ensureServer() ?: return null
        val id = java.util.UUID.randomUUID().toString().replace("-", "")
        sources[id] = source
        trim()
        return "http://$HOST:$bound/$id.mp4"
    }

    private fun trim() {
        if (sources.size <= MAX_ENTRIES) return
        sources.keys.take((sources.size - MAX_ENTRIES).coerceAtLeast(1)).forEach { sources.remove(it) }
    }

    private fun ensureServer(): Int? {
        port.takeIf { it > 0 }?.let { return it }
        return synchronized(serverLock) {
            port.takeIf { it > 0 }?.let { return@synchronized it }
            val socket = runCatching { ServerSocket(0, 50, InetAddress.getByName(HOST)) }.getOrNull()
                ?: return@synchronized null
            server = socket
            port = socket.localPort
            Thread({ acceptLoop(socket) }, "indstream-abyss-bridge").apply { isDaemon = true }.start()
            socket.localPort
        }
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (!socket.isClosed) {
            val clientSocket = runCatching { socket.accept() }.getOrNull() ?: continue
            Thread({ serve(clientSocket) }, "indstream-abyss-client").apply { isDaemon = true }.start()
        }
    }

    private fun serve(clientSocket: Socket) {
        try {
            clientSocket.soTimeout = 60_000
            val reader = BufferedReader(InputStreamReader(clientSocket.getInputStream(), StandardCharsets.ISO_8859_1))
            val requestLine = reader.readLine().orEmpty()
            if (requestLine.isBlank()) return
            val method = requestLine.substringBefore(' ').uppercase()
            val path = requestLine.split(' ').getOrNull(1)?.substringBefore('?').orEmpty()
            var range: String? = null
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                if (line.startsWith("Range:", ignoreCase = true)) range = line.substringAfter(':').trim()
            }
            val id = path.substringAfterLast('/').substringBefore('.')
            val source = sources[id] ?: run { writeEmpty(clientSocket, "404 Not Found"); return }
            serveSource(clientSocket, source, method, range)
        } catch (_: Throwable) {
            Unit
        } finally {
            runCatching { clientSocket.close() }
        }
    }

    private fun serveSource(clientSocket: Socket, source: Source, method: String, range: String?) {
        val size = source.size
        var start = 0L
        var end = size - 1
        val match = range?.let { Regex("""bytes=(\d*)-(\d*)""").find(it) }
        if (match != null) {
            val first = match.groupValues[1]
            val last = match.groupValues[2]
            if (first.isEmpty() && last.isNotEmpty()) {
                start = maxOf(0L, size - last.toLong())
            } else {
                if (first.isNotEmpty()) start = first.toLong()
                if (last.isNotEmpty()) end = minOf(last.toLong(), size - 1)
            }
        }
        val out = clientSocket.getOutputStream()
        if (start >= size || start > end) {
            out.write(
                ("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$size\r\n" +
                    "Content-Length: 0\r\nConnection: close\r\n\r\n").toByteArray(StandardCharsets.US_ASCII),
            )
            return
        }
        val status = if (match != null) "206 Partial Content" else "200 OK"
        val head = buildString {
            append("HTTP/1.1 ").append(status).append("\r\n")
            append("Content-Type: video/mp4\r\n")
            append("Accept-Ranges: bytes\r\n")
            append("Content-Length: ").append(end - start + 1).append("\r\n")
            if (match != null) append("Content-Range: bytes ").append(start).append('-').append(end).append('/').append(size).append("\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Cache-Control: no-store\r\nConnection: close\r\n\r\n")
        }
        out.write(head.toByteArray(StandardCharsets.US_ASCII))
        out.flush()
        if (method == "HEAD") return

        streamRange(source, start, end, out)
    }

    /**
     * Streams the requested byte window straight from the CDN in chunk-aligned ranges, so the
     * player gets its first bytes as they arrive instead of after a whole 2 MB chunk download.
     */
    private fun streamRange(source: Source, start: Long, end: Long, out: OutputStream) {
        for (window in windows(start, end, chunkSize(source.size))) {
            if (!pipe(source, window.index, window.offset, window.count, out)) return
        }
    }

    internal data class Window(val index: Long, val offset: Long, val count: Long)

    /** Splits a byte window into the CDN's fixed-size chunk ranges, byte exact. */
    internal fun windows(start: Long, end: Long, chunk: Long): List<Window> {
        if (chunk <= 0 || start > end) return emptyList()
        val out = ArrayList<Window>()
        var position = start
        while (position <= end) {
            val index = position / chunk
            val offset = position - index * chunk
            val count = minOf(chunk - offset, end - position + 1)
            out += Window(index, offset, count)
            position += count
        }
        return out
    }

    private fun pipe(source: Source, index: Long, offset: Long, count: Long, out: OutputStream): Boolean =
        runCatching {
            val request = Request.Builder().url(chunkUrl(source, index)).apply {
                mediaHeaders(source).forEach { (key, value) -> header(key, value) }
                header("Accept-Encoding", "identity")
                header("Range", "bytes=$offset-${offset + count - 1}")
            }.build()
            streamClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use false
                response.body.byteStream().use { input ->
                    if (response.code == 200 && offset > 0 && !skipFully(input, offset)) return@use false
                    val buffer = ByteArray(PIPE_BUFFER)
                    var sent = 0L
                    while (sent < count) {
                        val read = input.read(buffer, 0, minOf(buffer.size.toLong(), count - sent).toInt())
                        if (read <= 0) break
                        out.write(buffer, 0, read)
                        out.flush()
                        sent += read
                    }
                    sent == count
                }
            }
        }.getOrDefault(false)

    /** A CDN that ignores Range answers 200 with the whole chunk; drop the bytes we already have. */
    private fun skipFully(input: java.io.InputStream, count: Long): Boolean {
        var left = count
        while (left > 0) {
            val skipped = input.skip(left)
            if (skipped > 0) {
                left -= skipped
                continue
            }
            if (input.read() < 0) return false
            left--
        }
        return true
    }

    private fun writeEmpty(socket: Socket, status: String) {
        runCatching {
            socket.getOutputStream().write(
                "HTTP/1.1 $status\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    .toByteArray(StandardCharsets.US_ASCII),
            )
        }
    }
}
