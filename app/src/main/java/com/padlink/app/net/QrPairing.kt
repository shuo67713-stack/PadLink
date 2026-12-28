package com.padlink.app.net

import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.padlink.app.protocol.PadLinkProtocol
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

data class QrConnectTarget(
    val ips: List<String>,
    val port: Int,
    val name: String
) {
    val primaryIp: String get() = ips.firstOrNull().orEmpty()
}

/**
 * Offline QR pairing encoder/decoder (zero Google Play Services dependency).
 * Format: padlink://v1?ips=192.168.43.1,192.168.1.5&port=27189&name=OPPO+Pad+3+Pro
 */
object QrPairing {

    private const val SCHEME_PREFIX = "padlink://v1?"

    fun encodeUri(ips: List<String>, port: Int, name: String): String {
        val cleanIps = ips.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val encIps = URLEncoder.encode(cleanIps.joinToString(","), StandardCharsets.UTF_8.name())
        val encName = URLEncoder.encode(name.trim().ifEmpty { "Android Pad" }, StandardCharsets.UTF_8.name())
        return "${SCHEME_PREFIX}ips=$encIps&port=$port&name=$encName"
    }

    fun decodeUri(raw: String): QrConnectTarget? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null

        if (trimmed.startsWith(SCHEME_PREFIX)) {
            val query = trimmed.substring(SCHEME_PREFIX.length)
            val params = LinkedHashMap<String, String>()
            for (part in query.split("&")) {
                val idx = part.indexOf('=')
                if (idx <= 0) continue
                val key = part.substring(0, idx)
                val value = runCatching {
                    URLDecoder.decode(part.substring(idx + 1), StandardCharsets.UTF_8.name())
                }.getOrDefault(part.substring(idx + 1))
                params[key] = value
            }
            val ips = params["ips"]
                .orEmpty()
                .split(",")
                .map { it.trim() }
                .filter { isLikelyIpv4(it) }
                .distinct()
            if (ips.isEmpty()) return null
            val port = params["port"]?.toIntOrNull()?.takeIf { it in 1..65535 }
                ?: PadLinkProtocol.CONTROL_PORT
            val name = params["name"]?.trim().orEmpty().ifEmpty { ips.first() }
            return QrConnectTarget(ips = ips, port = port, name = name)
        }

        // Fallback: plain "ip" or "ip:port"
        val colon = trimmed.lastIndexOf(':')
        if (colon > 0) {
            val host = trimmed.substring(0, colon).trim()
            val port = trimmed.substring(colon + 1).trim().toIntOrNull()
            if (isLikelyIpv4(host) && port != null && port in 1..65535) {
                return QrConnectTarget(ips = listOf(host), port = port, name = host)
            }
        }
        if (isLikelyIpv4(trimmed)) {
            return QrConnectTarget(ips = listOf(trimmed), port = PadLinkProtocol.CONTROL_PORT, name = trimmed)
        }
        return null
    }

    fun isLikelyIpv4(ip: String): Boolean {
        val parts = ip.split(".")
        if (parts.size != 4) return false
        return parts.all { part ->
            val n = part.toIntOrNull() ?: return false
            n in 0..255
        }
    }

    fun generateQrBitmap(content: String, sizePx: Int = 520): Bitmap? {
        return runCatching {
            val hints = mapOf(
                EncodeHintType.CHARACTER_SET to "UTF-8",
                EncodeHintType.MARGIN to 2
            )
            val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
            val pixels = IntArray(sizePx * sizePx)
            for (y in 0 until sizePx) {
                val rowOffset = y * sizePx
                for (x in 0 until sizePx) {
                    pixels[rowOffset + x] = if (matrix.get(x, y)) Color.BLACK else Color.WHITE
                }
            }
            Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888).apply {
                setPixels(pixels, 0, sizePx, 0, 0, sizePx, sizePx)
            }
        }.getOrNull()
    }
}
