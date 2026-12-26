package com.v2ray.ang.ui

import java.io.ByteArrayOutputStream
import java.net.URI
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.Locale

data class ExternalImportInput(
    val action: String?,
    val type: String?,
    val text: String?,
    val data: String?
)

sealed interface ExternalImportResult {
    data class Valid(val url: String) : ExternalImportResult
    data object Invalid : ExternalImportResult
}

/**
 * Validates untrusted configuration links received through share or custom URI intents.
 */
object ExternalImportParser {

    private const val ACTION_SEND = "android.intent.action.SEND"
    private const val ACTION_VIEW = "android.intent.action.VIEW"
    private const val OUTER_SCHEME = "v2rayng"
    private const val HOST_INSTALL_CONFIG = "install-config"
    private const val HOST_INSTALL_SUB = "install-sub"

    internal const val MAX_INPUT_LENGTH = 16_384
    internal const val MAX_DECODED_BYTES = 16_384
    internal const val MAX_DECODED_CHARS = 16_384

    private val ALLOWED_PAYLOAD_SCHEMES = setOf(
        "http",
        "https",
        "vmess",
        "vless",
        "trojan",
        "ss",
        "shadowsocks",
        "socks",
        "socks4",
        "socks5",
        "wireguard",
        "hysteria",
        "hysteria2",
        "hy2",
        "masque",
        "tuic",
        "v2rayn"
    )

    private val SCHEME_PATTERN = Regex("^[a-z][a-z0-9+.-]*$")

    fun parse(input: ExternalImportInput): ExternalImportResult {
        return when (input.action) {
            ACTION_SEND -> parseSend(input)
            ACTION_VIEW -> parseView(input)
            else -> ExternalImportResult.Invalid
        }
    }

    private fun parseSend(input: ExternalImportInput): ExternalImportResult {
        val mimeType = input.type?.substringBefore(';')?.trim()?.lowercase(Locale.US)
        if (mimeType != "text/plain") return ExternalImportResult.Invalid
        val raw = input.text?.trim().orEmpty()
        if (raw.isEmpty() || raw.length > MAX_INPUT_LENGTH) return ExternalImportResult.Invalid
        val decoded = StrictPercentDecoder.decode(raw) ?: return ExternalImportResult.Invalid
        return validatePayload(decoded)
    }

    private fun parseView(input: ExternalImportInput): ExternalImportResult {
        val rawData = input.data?.trim().orEmpty()
        if (rawData.isEmpty() || rawData.length > MAX_INPUT_LENGTH) {
            return ExternalImportResult.Invalid
        }
        val outer = try {
            URI(rawData)
        } catch (_: Exception) {
            return ExternalImportResult.Invalid
        }
        if (!OUTER_SCHEME.equals(outer.scheme, ignoreCase = true)) {
            return ExternalImportResult.Invalid
        }
        if (outer.userInfo != null) return ExternalImportResult.Invalid
        val host = outer.host?.lowercase(Locale.US)
        if (host != HOST_INSTALL_CONFIG && host != HOST_INSTALL_SUB) {
            return ExternalImportResult.Invalid
        }

        val rawQuery = outer.rawQuery ?: return ExternalImportResult.Invalid
        val rawUrl = extractRawQueryParameter(rawQuery, "url") ?: return ExternalImportResult.Invalid
        var decodedUrl = StrictPercentDecoder.decode(rawUrl)?.trim().orEmpty()
        if (decodedUrl.isEmpty()) return ExternalImportResult.Invalid

        val rawFragment = outer.rawFragment
        val decodedFragment = if (rawFragment.isNullOrEmpty()) {
            ""
        } else {
            StrictPercentDecoder.decode(rawFragment) ?: return ExternalImportResult.Invalid
        }
        if (decodedFragment.isNotEmpty() && !decodedUrl.contains('#')) {
            decodedUrl += "#$decodedFragment"
        }

        return validatePayload(decodedUrl)
    }

    private fun extractRawQueryParameter(rawQuery: String, name: String): String? {
        for (part in rawQuery.split('&')) {
            val separator = part.indexOf('=')
            val key = if (separator >= 0) part.substring(0, separator) else part
            if (key == name) {
                return if (separator >= 0) part.substring(separator + 1) else ""
            }
        }
        return null
    }

    private fun validatePayload(candidate: String): ExternalImportResult {
        val payload = candidate.trim()
        if (payload.isEmpty() || payload.length > MAX_DECODED_CHARS) {
            return ExternalImportResult.Invalid
        }
        if (payload.any { it.code < 0x20 || it.code == 0x7F }) {
            return ExternalImportResult.Invalid
        }

        val colon = payload.indexOf(':')
        if (colon <= 0 || !payload.startsWith("//", colon + 1)) {
            return ExternalImportResult.Invalid
        }
        val scheme = payload.substring(0, colon).lowercase(Locale.US)
        if (!SCHEME_PATTERN.matches(scheme) || scheme !in ALLOWED_PAYLOAD_SCHEMES) {
            return ExternalImportResult.Invalid
        }
        return ExternalImportResult.Valid(payload)
    }
}

internal object StrictPercentDecoder {

    fun decode(input: String?): String? {
        if (input == null || input.length > ExternalImportParser.MAX_INPUT_LENGTH) return null
        val output = ByteArrayOutputStream(minOf(input.length, ExternalImportParser.MAX_DECODED_BYTES))
        try {
            var index = 0
            while (index < input.length) {
                if (input[index] == '%') {
                    if (index + 2 >= input.length) return null
                    val high = hexValue(input[index + 1])
                    val low = hexValue(input[index + 2])
                    if (high < 0 || low < 0) return null
                    output.write((high shl 4) or low)
                    if (output.size() > ExternalImportParser.MAX_DECODED_BYTES) return null
                    index += 3
                } else {
                    var end = index
                    while (end < input.length && input[end] != '%') end++
                    val segment = input.substring(index, end)
                    val encoder = Charsets.UTF_8.newEncoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                    val encoded = encoder.encode(CharBuffer.wrap(segment))
                    val bytes = ByteArray(encoded.remaining())
                    encoded.get(bytes)
                    if (output.size() + bytes.size > ExternalImportParser.MAX_DECODED_BYTES) return null
                    output.write(bytes)
                    index = end
                }
            }

            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            val result = decoder.decode(ByteBuffer.wrap(output.toByteArray())).toString()
            if (result.length > ExternalImportParser.MAX_DECODED_CHARS) return null
            return result
        } catch (_: CharacterCodingException) {
            return null
        } catch (_: Exception) {
            return null
        }
    }

    private fun hexValue(char: Char): Int {
        return when (char) {
            in '0'..'9' -> char - '0'
            in 'a'..'f' -> char - 'a' + 10
            in 'A'..'F' -> char - 'A' + 10
            else -> -1
        }
    }
}
