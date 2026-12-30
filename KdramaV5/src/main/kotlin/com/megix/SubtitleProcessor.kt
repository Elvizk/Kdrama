package com.megix

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.zip.ZipInputStream
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

enum class SubtitleFormat(val ext: String, val mimeType: String) {
    SRT("srt", "application/x-subrip"),
    VTT("vtt", "text/vtt; charset=utf-8"),
    ASS("ass", "text/x-ssa; charset=utf-8"),
}

sealed class SubtitleProcessResult {
    data class Ready(
        val text: String,
        val format: SubtitleFormat,
        val transformed: Boolean,
        val note: String = "",
    ) : SubtitleProcessResult()

    data class Rejected(val reason: String) : SubtitleProcessResult()
}

/**
 * Pipeline común de subtítulos (v512): detecta por contenido (no por extensión),
 * valida SRT/VTT/ASS, extrae ZIP en memoria (límites anti zip-bomb, sin disco)
 * y descifra los cues AES-128-CBC de KissKH.
 *
 * No usa APIs de Android para poder probarse en JVM; no hace HTTP ni logging.
 */
object SubtitleProcessor {
    const val MAX_INPUT_BYTES = 8 * 1024 * 1024
    const val MAX_TEXT_CHARS = 4_000_000
    private const val MAX_ZIP_ENTRIES = 5
    private const val MAX_ZIP_TOTAL_BYTES = 8 * 1024 * 1024

    // KissKH (`kisskh.co/scripts.js?v=2`, verificado 2026-12-30):
    // AES-128-CBC, cada línea de cue es base64 del ciphertext con PKCS#7.
    private const val KISSKH_AES_KEY = "8056483646328763"
    private const val KISSKH_AES_IV = "6852612370185273"
    private const val MAX_DECRYPT_FAILURE_RATIO_NUM = 1
    private const val MAX_DECRYPT_FAILURE_RATIO_DEN = 5

    private val SRT_TIMING = Regex(
        """(?m)^\s*\d{1,3}:\d{2}:\d{2}[,.]\d{1,3}\s*-->\s*\d{1,3}:\d{2}:\d{2}[,.]\d{1,3}"""
    )
    private val SRT_TIMING_LINE = Regex(
        """^\s*\d{1,3}:\d{2}:\d{2}[,.]\d{1,3}\s*-->\s*\d{1,3}:\d{2}:\d{2}[,.]\d{1,3}.*$"""
    )
    private val VTT_TIMING = Regex(
        """(?m)^\s*(?:\d{1,3}:)?\d{2}:\d{2}\.\d{3}\s+-->\s+(?:\d{1,3}:)?\d{2}:\d{2}\.\d{3}"""
    )
    private val ASS_DIALOGUE = Regex("""(?m)^\s*Dialogue\s*:""")
    private val BASE64_LINE = Regex("""^[A-Za-z0-9+/]+={0,2}$""")
    private val SRT_BLOCK_SPLIT = Regex("""\n[ \t]*\n+""")

    private val DOWNLOAD_ERROR_MARKERS = listOf(
        "error getting sub",
        "error getting subtitle",
        "subtitle not found",
    )

    private data class DecodedText(val text: String, val legacyEncoding: Boolean)
    private data class SrtCue(val timing: String, val body: List<String>)
    private data class ZipCandidate(val name: String, val bytes: ByteArray)

    private sealed class DecryptOutcome {
        data object Unchanged : DecryptOutcome()
        data class Decrypted(val text: String, val okCues: Int, val failedCues: Int) : DecryptOutcome()
        data class Failed(val reason: String) : DecryptOutcome()
    }

    fun process(raw: ByteArray, langHint: String? = null): SubtitleProcessResult {
        if (raw.isEmpty()) return SubtitleProcessResult.Rejected("vacio")
        if (raw.size > MAX_INPUT_BYTES) return SubtitleProcessResult.Rejected("demasiado_grande")

        return when {
            isZipLocalHeader(raw) -> processZip(raw, langHint)
            isZipFamily(raw) -> SubtitleProcessResult.Rejected("zip_no_soportado")
            else -> processTextBytes(raw, fromZip = false)
        }
    }

    private fun isZipLocalHeader(raw: ByteArray): Boolean =
        raw.size >= 4 && raw[0] == 0x50.toByte() && raw[1] == 0x4B.toByte() &&
            raw[2] == 0x03.toByte() && raw[3] == 0x04.toByte()

    private fun isZipFamily(raw: ByteArray): Boolean =
        raw.size >= 2 && raw[0] == 0x50.toByte() && raw[1] == 0x4B.toByte()

    private fun processZip(raw: ByteArray, langHint: String?): SubtitleProcessResult {
        val candidates = ArrayList<ZipCandidate>()
        var entryCount = 0
        var totalUncompressed = 0

        try {
            ZipInputStream(ByteArrayInputStream(raw)).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    entryCount++
                    if (entryCount > MAX_ZIP_ENTRIES) {
                        return SubtitleProcessResult.Rejected("zip_demasiadas_entradas")
                    }
                    if (entry.isDirectory) continue

                    val remaining = MAX_ZIP_TOTAL_BYTES - totalUncompressed
                    if (remaining <= 0) return SubtitleProcessResult.Rejected("zip_bomba")
                    val data = readLimited(zip, remaining)
                        ?: return SubtitleProcessResult.Rejected("zip_bomba")
                    totalUncompressed += data.size
                    if (data.isEmpty() || isZipFamily(data)) continue
                    candidates.add(ZipCandidate(entry.name.orEmpty(), data))
                }
            }
        } catch (_: Exception) {
            return SubtitleProcessResult.Rejected("zip_corrupto")
        }

        if (candidates.isEmpty()) return SubtitleProcessResult.Rejected("zip_sin_archivos")

        val valid = ArrayList<Pair<ZipCandidate, SubtitleProcessResult.Ready>>()
        for (candidate in candidates) {
            val result = processTextBytes(candidate.bytes, fromZip = true)
            if (result is SubtitleProcessResult.Ready) valid.add(candidate to result)
        }
        if (valid.isEmpty()) return SubtitleProcessResult.Rejected("zip_sin_subtitulo_valido")

        val chosen = valid.firstOrNull { zipNameMatchesLanguage(it.first.name, langHint) }
            ?: valid.first()
        val name = chosen.first.name.substringAfterLast('/').take(80)
        return chosen.second.copy(note = "zip:$name")
    }

    private fun readLimited(input: java.io.InputStream, maxBytes: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (read == 0) continue
            total += read
            if (total > maxBytes) return null
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    private fun zipNameMatchesLanguage(name: String, langHint: String?): Boolean {
        if (langHint.isNullOrBlank()) return false
        val canonical = getLanguage(langHint) ?: langHint
        val aliases = LinkedHashSet<String>()
        aliases.add(canonical.lowercase(Locale.ROOT))
        languageMap[canonical]?.forEach { aliases.add(it.lowercase(Locale.ROOT)) }
        val base = name.substringAfterLast('/').lowercase(Locale.ROOT)
        val tokens = base.split(Regex("[^a-z0-9]+")).filter { it.isNotBlank() }
        return aliases.any { alias ->
            alias.isNotBlank() && (alias in tokens || (alias.length >= 3 && base.contains(alias)))
        }
    }

    private fun processTextBytes(raw: ByteArray, fromZip: Boolean): SubtitleProcessResult {
        val decoded = decodeTextBytes(raw)
            ?: return SubtitleProcessResult.Rejected("texto_invalido")

        val normalized = decoded.text
            .removePrefix("\uFEFF")
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .trim()
        if (normalized.isEmpty()) return SubtitleProcessResult.Rejected("vacio")
        if (normalized.length > MAX_TEXT_CHARS) return SubtitleProcessResult.Rejected("demasiado_grande")

        checkContentIssue(normalized)?.let { return SubtitleProcessResult.Rejected(it) }

        val format = detectFormat(normalized)
            ?: return SubtitleProcessResult.Rejected("sin_cues")

        var output = normalized
        var transformed = fromZip || decoded.legacyEncoding
        var note = when {
            fromZip -> "zip"
            decoded.legacyEncoding -> "encoding"
            else -> ""
        }

        if (format == SubtitleFormat.SRT) {
            when (val outcome = decryptSrtIfNeeded(normalized)) {
                is DecryptOutcome.Unchanged -> Unit
                is DecryptOutcome.Failed ->
                    return SubtitleProcessResult.Rejected(outcome.reason)
                is DecryptOutcome.Decrypted -> {
                    output = outcome.text
                    transformed = true
                    note = if (outcome.failedCues == 0) {
                        "aes_ok=${outcome.okCues}"
                    } else {
                        "aes_ok=${outcome.okCues},aes_descartados=${outcome.failedCues}"
                    }
                }
            }
        }

        checkContentIssue(output)?.let { return SubtitleProcessResult.Rejected(it) }
        val finalFormat = detectFormat(output)
            ?: return SubtitleProcessResult.Rejected("sin_cues_tras_proceso")
        return SubtitleProcessResult.Ready(output, finalFormat, transformed, note)
    }

    private fun decodeTextBytes(raw: ByteArray): DecodedText? {
        // UTF-16 con BOM (común en algunos SRT de OpenSubtitles).
        if (raw.size >= 2) {
            val b0 = raw[0].toInt() and 0xFF
            val b1 = raw[1].toInt() and 0xFF
            if (b0 == 0xFF && b1 == 0xFE) {
                val text = decodeStrict(raw, 2, raw.size - 2, StandardCharsets.UTF_16LE)
                    ?: return null
                return DecodedText(text, legacyEncoding = true)
            }
            if (b0 == 0xFE && b1 == 0xFF) {
                val text = decodeStrict(raw, 2, raw.size - 2, StandardCharsets.UTF_16BE)
                    ?: return null
                return DecodedText(text, legacyEncoding = true)
            }
        }

        // Sin BOM UTF-16, un NUL es señal de binario (no de subtítulo de texto).
        if (raw.any { it == 0.toByte() }) return null

        val utf8Start = if (
            raw.size >= 3 && raw[0] == 0xEF.toByte() && raw[1] == 0xBB.toByte() && raw[2] == 0xBF.toByte()
        ) 3 else 0
        val utf8 = decodeStrict(raw, utf8Start, raw.size - utf8Start, StandardCharsets.UTF_8)
        if (utf8 != null) return DecodedText(utf8, legacyEncoding = false)

        // OpenSubtitles suele servir SRT en Windows-1252 / ISO-8859-1.
        val cp1252 = decodeStrict(raw, 0, raw.size, Charset.forName("windows-1252"))
        if (cp1252 != null && !cp1252.contains('\uFFFD')) {
            return DecodedText(cp1252, legacyEncoding = true)
        }
        val latin1 = decodeStrict(raw, 0, raw.size, StandardCharsets.ISO_8859_1) ?: return null
        return DecodedText(latin1, legacyEncoding = true)
    }

    private fun decodeStrict(
        bytes: ByteArray,
        offset: Int,
        length: Int,
        charset: Charset,
    ): String? {
        if (length < 0) return null
        return try {
            val decoder = charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            decoder.decode(ByteBuffer.wrap(bytes, offset, length)).toString()
        } catch (_: CharacterCodingException) {
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun checkContentIssue(text: String): String? {
        if (text.any { it == '\uFFFD' || it == '\u0000' }) return "encoding_invalido"
        if (hasDisallowedControls(text)) return "binario"

        val lower = text.lowercase(Locale.ROOT)
        if (DOWNLOAD_ERROR_MARKERS.any { lower.contains(it) }) return "error_descarga"

        val head = text.trimStart().take(512).lowercase(Locale.ROOT)
        if (head.startsWith("<!doctype html") || head.startsWith("<html") ||
            head.startsWith("<head") || head.startsWith("<body") || head.contains("<html")
        ) return "html"
        return null
    }

    private fun hasDisallowedControls(text: String): Boolean {
        for (c in text) {
            if (c == '\n' || c == '\r' || c == '\t') continue
            if (c.code < 0x20 || c.code == 0x7F) return true
        }
        return false
    }

    fun detectFormat(text: String): SubtitleFormat? {
        val trimmed = text.trimStart()
        if (trimmed.startsWith("WEBVTT") && VTT_TIMING.containsMatchIn(text)) {
            return SubtitleFormat.VTT
        }
        if (text.contains("[Events]") && ASS_DIALOGUE.containsMatchIn(text)) {
            return SubtitleFormat.ASS
        }
        if (SRT_TIMING.containsMatchIn(text)) {
            return SubtitleFormat.SRT
        }
        return null
    }

    @OptIn(ExperimentalEncodingApi::class)
    private fun looksEncryptedLine(line: String): Boolean {
        val candidate = line.trim()
        if (candidate.length < 16 || candidate.length % 4 != 0) return false
        if (!BASE64_LINE.matches(candidate)) return false
        val decoded = try {
            Base64.Default.decode(candidate)
        } catch (_: Exception) {
            return false
        }
        return decoded.size >= 16 && decoded.size % 16 == 0
    }

    private fun parseSrtCues(text: String): List<SrtCue>? {
        val blocks = text.trim().split(SRT_BLOCK_SPLIT)
        if (blocks.isEmpty()) return null
        val cues = ArrayList<SrtCue>(blocks.size)
        for (block in blocks) {
            if (block.isBlank()) continue
            val lines = block.split('\n')
            val timingIdx = lines.indexOfFirst { SRT_TIMING_LINE.matches(it.trim()) }
            if (timingIdx < 0) return null
            var body = lines.drop(timingIdx + 1)
            while (body.isNotEmpty() && body.last().isBlank()) body = body.dropLast(1)
            cues.add(SrtCue(lines[timingIdx].trim(), body))
        }
        return cues.takeIf { it.isNotEmpty() }
    }

    private fun decryptSrtIfNeeded(text: String): DecryptOutcome {
        val cues = parseSrtCues(text) ?: return DecryptOutcome.Unchanged
        val encryptedCues = cues.count { cue -> cue.body.any { looksEncryptedLine(it) } }
        if (encryptedCues == 0) return DecryptOutcome.Unchanged
        // Solo intentamos AES cuando la mayoría de cues son base64 con bloques de 16 bytes;
        // así evitamos descartar subtítulos planos con alguna línea alfanumérica larga.
        if (encryptedCues * 2 < cues.size) return DecryptOutcome.Unchanged

        val out = StringBuilder(text.length)
        var emitted = 0
        var okCues = 0
        var failedCues = 0
        for (cue in cues) {
            var hasEncryptedLine = false
            var failed = false
            val body = ArrayList<String>(cue.body.size)
            for (line in cue.body) {
                if (!looksEncryptedLine(line)) {
                    body.add(line)
                    continue
                }
                hasEncryptedLine = true
                val decrypted = decryptCue(line.trim())
                if (decrypted == null) {
                    failed = true
                    break
                }
                body.addAll(decrypted.split('\n'))
            }

            if (hasEncryptedLine) {
                if (failed) {
                    failedCues++
                    continue
                }
                okCues++
            }

            if (body.isEmpty()) continue
            emitted++
            out.append(emitted).append('\n')
                .append(cue.timing).append('\n')
                .append(body.joinToString("\n")).append("\n\n")
        }

        val attempted = okCues + failedCues
        if (okCues == 0) return DecryptOutcome.Failed("aes_fallidos")
        if (failedCues > 0 && failedCues * MAX_DECRYPT_FAILURE_RATIO_DEN > attempted * MAX_DECRYPT_FAILURE_RATIO_NUM) {
            return DecryptOutcome.Failed("aes_fallidos=$failedCues/$attempted")
        }
        if (emitted == 0) return DecryptOutcome.Failed("aes_sin_cues")

        return DecryptOutcome.Decrypted(out.toString().trimEnd() + "\n", okCues, failedCues)
    }

    @OptIn(ExperimentalEncodingApi::class)
    private fun decryptCue(line: String): String? {
        val raw = try {
            Base64.Default.decode(line)
        } catch (_: Exception) {
            return null
        }
        if (raw.isEmpty() || raw.size % 16 != 0) return null

        val key = SecretKeySpec(KISSKH_AES_KEY.toByteArray(StandardCharsets.UTF_8), "AES")
        val iv = IvParameterSpec(KISSKH_AES_IV.toByteArray(StandardCharsets.UTF_8))

        val pkcsPlain = try {
            Cipher.getInstance("AES/CBC/PKCS5Padding").run {
                init(Cipher.DECRYPT_MODE, key, iv)
                doFinal(raw)
            }
        } catch (_: Exception) {
            null
        }

        val plain = pkcsPlain ?: try {
            // Tolerancia a emisores sin padding PKCS#7: desciframos el bloque y validamos UTF-8/controles.
            Cipher.getInstance("AES/CBC/NoPadding").run {
                init(Cipher.DECRYPT_MODE, key, iv)
                doFinal(raw)
            }
        } catch (_: Exception) {
            return null
        }

        val decoded = decodeStrict(plain, 0, plain.size, StandardCharsets.UTF_8) ?: return null
        val cleaned = decoded.trimEnd('\u0000')
        if (cleaned.isBlank()) return null
        if (cleaned.contains('\uFFFD') || hasDisallowedControls(cleaned.replace("\r\n", "\n").replace('\r', '\n'))) {
            return null
        }
        return cleaned.replace("\r\n", "\n").replace('\r', '\n')
    }
}
