package com.megix

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.LinkedHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Servidor HTTP loopback mínimo (127.0.0.1, puerto efímero) para entregar
 * subtítulos transformados (ZIP extraído, AES descifrado, charset normalizado)
 * a ExoPlayer, que solo consume http(s).
 *
 * - Solo GET, ruta con token aleatorio de 128 bits (nunca se loguea).
 * - TTL absoluto de 30 min, LRU con tope de 64 entradas y 50 MB.
 * - Preflight único con HttpURLConnection: si Android bloquea cleartext
 *   (`Cleartext HTTP traffic not permitted`), se desactiva para esta sesión
 *   y `publish` devuelve null (el llamador descarta el subtítulo transformado).
 */
object SubtitleLocalServer {
    const val DEFAULT_TTL_MS = 30 * 60 * 1000L
    private const val MAX_ENTRY_BYTES = 8 * 1024 * 1024
    private const val MAX_TOTAL_BYTES = 50L * 1024 * 1024
    private const val MAX_ENTRIES = 64
    private const val MAX_REQUEST_BYTES = 8192
    private const val LOOPBACK_HOST = "127.0.0.1"
    private const val PREFLIGHT_TIMEOUT_MS = 1800

    private val PATH_REGEX = Regex("""^/[0-9a-f]{32}\.(?:srt|vtt|ass)$""")
    private val lock = Any()
    private val lifecycleLock = Any()
    private val random = SecureRandom()
    private val entries = LinkedHashMap<String, Entry>(16, 0.75f, true)
    private val hashIndex = HashMap<String, String>()
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "KdramaSubtitleServer-Cleanup").apply { isDaemon = true }
    }

    private data class Entry(
        val bytes: ByteArray,
        val format: SubtitleFormat,
        val expiresAt: Long,
        val contentKey: String,
    )

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var port: Int = 0

    @Volatile
    private var disabled: Boolean = false

    @Volatile
    private var verified: Boolean = false

    @Volatile
    private var totalBytes: Long = 0L

    @Volatile
    var lastError: String? = null
        private set

    /**
     * Publica `text` y devuelve la URL loopback, o null si el servidor está
     * deshabilitado, la entrada excede límites o el preflight falló.
     */
    fun publish(
        text: String,
        format: SubtitleFormat,
        ttlMs: Long = DEFAULT_TTL_MS,
    ): String? {
        if (disabled) return null
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.isEmpty() || bytes.size > MAX_ENTRY_BYTES) {
            lastError = "tamano_entrada"
            return null
        }

        val boundPort = ensureStarted() ?: return null
        val now = System.currentTimeMillis()
        val safeTtl = ttlMs.coerceIn(1_000L, DEFAULT_TTL_MS)
        val contentKey = contentKey(bytes, format)

        val path = synchronized(lock) {
            pruneExpiredLocked(now)
            // Mismo contenido + formato => misma URL: sirve para dedupe y ahorra memoria.
            val existingPath = hashIndex[contentKey]
            if (existingPath != null && verified) {
                val existing = entries.remove(existingPath)
                if (existing != null) {
                    entries[existingPath] = existing // mover al final (LRU)
                    return@synchronized existingPath
                }
                hashIndex.remove(contentKey)
            }
            while (entries.isNotEmpty() && (entries.size >= MAX_ENTRIES || totalBytes + bytes.size > MAX_TOTAL_BYTES)) {
                removeEldestLocked()
            }
            if (bytes.size.toLong() > MAX_TOTAL_BYTES) {
                lastError = "tamano_total"
                return null
            }
            var candidate: String
            do {
                candidate = "/${randomToken()}.${format.ext}"
            } while (entries.containsKey(candidate))
            entries[candidate] = Entry(bytes, format, now + safeTtl, contentKey)
            hashIndex[contentKey] = candidate
            totalBytes += bytes.size
            candidate
        }

        val url = "http://$LOOPBACK_HOST:$boundPort$path"
        if (verified) return url

        val reachable = preflight(url)
        if (!reachable) {
            synchronized(lock) { removeEntryLocked(path) }
            disabled = true
            return null
        }
        verified = true
        return url
    }

    private fun ensureStarted(): Int? {
        val current = port
        if (current > 0) return current
        synchronized(lifecycleLock) {
            if (port > 0) return port
            if (disabled) return null
            return try {
                val socket = ServerSocket()
                socket.reuseAddress = true
                socket.bind(InetSocketAddress(InetAddress.getByName(LOOPBACK_HOST), 0), 8)
                serverSocket = socket
                port = socket.localPort
                Thread({ acceptLoop(socket) }, "KdramaSubtitleServer-Accept").apply {
                    isDaemon = true
                    start()
                }
                scheduler.scheduleWithFixedDelay(
                    { cleanup() },
                    60_000L,
                    60_000L,
                    TimeUnit.MILLISECONDS,
                )
                port
            } catch (e: Exception) {
                lastError = "start:${e.javaClass.simpleName}"
                disabled = true
                null
            }
        }
    }

    private fun preflight(url: String): Boolean {
        val connection = try {
            URL(url).openConnection() as HttpURLConnection
        } catch (e: Exception) {
            lastError = "preflight:${e.javaClass.simpleName}"
            return false
        }
        return try {
            connection.connectTimeout = PREFLIGHT_TIMEOUT_MS
            connection.readTimeout = PREFLIGHT_TIMEOUT_MS
            connection.requestMethod = "GET"
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.setRequestProperty("Connection", "close")
            val code = connection.responseCode
            if (code == 200) {
                connection.inputStream.use { stream ->
                    val sink = ByteArray(256)
                    while (stream.read(sink) >= 0) Unit
                }
                true
            } else {
                lastError = "preflight_http_$code"
                false
            }
        } catch (e: Exception) {
            // No incluir la URL (contiene el token) ni el mensaje crudo.
            lastError = "preflight:${e.javaClass.simpleName}"
            false
        } finally {
            connection.disconnect()
        }
    }

    private fun acceptLoop(server: ServerSocket) {
        while (!server.isClosed) {
            try {
                server.accept().use { client -> handleClient(client) }
            } catch (_: SocketException) {
                if (server.isClosed) return
            } catch (_: Exception) {
                // Un cliente defectuoso no debe tumbar el loop de aceptación.
            }
        }
    }

    private fun handleClient(client: Socket) {
        client.soTimeout = 2000
        val input = client.getInputStream()
        val output = client.getOutputStream()
        val headers = readHeaders(input)
        if (headers == null) {
            sendResponse(output, 400, "Bad Request", null)
            return
        }
        val requestLine = headers.substringBefore("\r\n").substringBefore("\n").trim()
        val parts = requestLine.split(' ')
        if (parts.size < 2) {
            sendResponse(output, 400, "Bad Request", null)
            return
        }
        val method = parts[0]
        val target = parts[1].substringBefore('?')
        if (method != "GET") {
            sendResponse(output, 405, "Method Not Allowed", null, mapOf("Allow" to "GET"))
            return
        }
        if (target.length > 160 || !PATH_REGEX.matches(target)) {
            sendResponse(output, 404, "Not Found", null)
            return
        }

        val entry = lookup(target)
        if (entry == null) {
            sendResponse(output, 404, "Not Found", null)
        } else {
            sendResponse(
                output,
                200,
                "OK",
                entry.bytes,
                mapOf(
                    "Content-Type" to entry.format.mimeType,
                    "Cache-Control" to "no-store",
                    "X-Content-Type-Options" to "nosniff",
                ),
            )
        }
    }

    private fun lookup(path: String): Entry? = synchronized(lock) {
        val now = System.currentTimeMillis()
        pruneExpiredLocked(now)
        return entries[path]
    }

    private fun cleanup() {
        synchronized(lock) {
            pruneExpiredLocked(System.currentTimeMillis())
        }
    }

    private fun pruneExpiredLocked(now: Long) {
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            val item = iterator.next()
            if (item.value.expiresAt <= now) {
                totalBytes -= item.value.bytes.size
                removeHashIndexLocked(item.key, item.value.contentKey)
                iterator.remove()
            }
        }
        if (entries.isEmpty()) totalBytes = 0L
    }

    private fun removeEldestLocked() {
        val iterator = entries.entries.iterator()
        if (!iterator.hasNext()) return
        val eldest = iterator.next()
        totalBytes -= eldest.value.bytes.size
        removeHashIndexLocked(eldest.key, eldest.value.contentKey)
        iterator.remove()
    }

    private fun removeEntryLocked(path: String) {
        val existing = entries.remove(path) ?: return
        totalBytes -= existing.bytes.size
        removeHashIndexLocked(path, existing.contentKey)
        if (entries.isEmpty()) totalBytes = 0L
    }

    private fun removeHashIndexLocked(path: String, contentKey: String) {
        if (hashIndex[contentKey] == path) hashIndex.remove(contentKey)
    }

    private fun contentKey(bytes: ByteArray, format: SubtitleFormat): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val out = StringBuilder(digest.size * 2 + 1 + format.ext.length)
        val hex = "0123456789abcdef"
        for (b in digest) {
            val value = b.toInt() and 0xFF
            out.append(hex[value ushr 4]).append(hex[value and 0x0F])
        }
        out.append(':').append(format.ext)
        return out.toString()
    }

    private fun randomToken(): String {
        val bytes = ByteArray(16)
        random.nextBytes(bytes)
        val out = CharArray(bytes.size * 2)
        val hex = "0123456789abcdef"
        for (i in bytes.indices) {
            val value = bytes[i].toInt() and 0xFF
            out[i * 2] = hex[value ushr 4]
            out[i * 2 + 1] = hex[value and 0x0F]
        }
        return String(out)
    }

    private fun readHeaders(input: InputStream): String? {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(512)
        while (out.size() < MAX_REQUEST_BYTES) {
            val read = input.read(buffer)
            if (read < 0) break
            if (read == 0) continue
            out.write(buffer, 0, read)
            val current = String(out.toByteArray(), Charsets.ISO_8859_1)
            if (current.contains("\r\n\r\n") || current.contains("\n\n")) return current
        }
        return if (out.size() == 0) null else String(out.toByteArray(), Charsets.ISO_8859_1)
    }

    private fun sendResponse(
        output: java.io.OutputStream,
        code: Int,
        reason: String,
        body: ByteArray?,
        extraHeaders: Map<String, String> = emptyMap(),
    ) {
        val header = StringBuilder("HTTP/1.1 ")
            .append(code).append(' ').append(reason).append("\r\n")
            .append("Content-Length: ").append(body?.size ?: 0).append("\r\n")
            .append("Connection: close\r\n")
        for ((name, value) in extraHeaders) {
            header.append(name).append(": ").append(value).append("\r\n")
        }
        header.append("\r\n")
        output.write(header.toString().toByteArray(Charsets.US_ASCII))
        if (body != null) output.write(body)
        output.flush()
    }
}
