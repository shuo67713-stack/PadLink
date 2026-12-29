package com.padlink.app.extend

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.net.InetSocketAddress
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.*

/** The QR pins the viewer and grants one host admission. No system CA or plaintext fallback. */
internal object DeskTls {
    private const val ALIAS = "PadLink.DesktopViewer.v1"
    private fun digest(cert: X509Certificate) = MessageDigest.getInstance("SHA-256").digest(cert.encoded)

    fun listen(ips: List<String>): Pair<SSLServerSocket, DeskInvite> {
        require(ips.isNotEmpty()) { "未找到局域网地址" }
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!keys.containsAlias(ALIAS)) {
            val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
                .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512).build()
            KeyPairGenerator.getInstance("EC", "AndroidKeyStore").apply { initialize(spec) }.generateKeyPair()
        }
        val pin = digest(keys.getCertificate(ALIAS) as X509Certificate)
        val km = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keys, null) }
        val tls = SSLContext.getInstance("TLS").apply { init(km.keyManagers, null, null) }
        val token = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val server = tls.serverSocketFactory.createServerSocket(0, 4) as SSLServerSocket
        return server to DeskInvite(ips.take(8), server.localPort, pin, token)
    }

    fun connect(
        invite: DeskInvite,
        channel: Byte,
        trafficClass: Int,
        preferredIp: String? = null,
        track: (SSLSocket) -> Unit
    ): SSLSocket {
        val trust = object : X509TrustManager {
            override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
            override fun checkClientTrusted(chain: Array<X509Certificate>, auth: String) { throw CertificateException() }
            override fun checkServerTrusted(chain: Array<X509Certificate>, auth: String) {
                if (chain.isEmpty() || !MessageDigest.isEqual(invite.pin, digest(chain[0]))) throw CertificateException("证书不匹配")
            }
        }
        val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
        val targets = if (!preferredIp.isNullOrBlank()) {
            (listOf(preferredIp) + invite.ips).distinct()
        } else {
            invite.ips
        }
        for (ip in targets) {
            val socket = tls.socketFactory.createSocket() as SSLSocket
            try {
                track(socket)
                socket.tcpNoDelay = true
                runCatching { socket.trafficClass = trafficClass }
                socket.soTimeout = 5000
                socket.connect(InetSocketAddress(ip, invite.port), 2200)
                socket.startHandshake()
                socket.outputStream.write(invite.token)
                socket.outputStream.write(channel.toInt())
                socket.outputStream.flush()
                return socket
            } catch (e: java.io.IOException) { runCatching { socket.close() } }
        }
        error("连接失败，请检查同一局域网并重新扫码")
    }
}
