package com.androidlinuxremote.agent.transport

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import java.math.BigInteger
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Calendar
import java.util.Date
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager
import javax.security.auth.x500.X500Principal

data class TlsCertInfo(
    val pairingPin: String,
    val fingerprintHex: String,
    val fingerprintColon: String,
)

/**
 * Generates and persists a self-signed ECDSA P-256 TLS certificate in Android Keystore
 * and derives the deterministic 6-digit pairing PIN matching `linux-client/src/transport/tls.rs`.
 */
object TlsIdentity {
    private const val TAG = "TlsIdentity"
    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    // v2 includes DIGEST_NONE required by Conscrypt's NONEwithECDSA TLS server handshake upcalls.
    private const val KEY_ALIAS = "android_remote_tls_v2"

    /**
     * Pure deterministic 6-digit PIN + 32-byte SHA-256 fingerprint derivation from DER cert bytes.
     * Matches Rust `derive_pairing_pin()` identically.
     */
    fun derivePairingPin(certDer: ByteArray): Pair<String, ByteArray> {
        val hash = MessageDigest.getInstance("SHA-256").digest(certDer)
        val unsigned32: Long =
            ((hash[0].toLong() and 0xFF) shl 24) or
                ((hash[1].toLong() and 0xFF) shl 16) or
                ((hash[2].toLong() and 0xFF) shl 8) or
                (hash[3].toLong() and 0xFF)
        val pin = String.format("%06d", unsigned32 % 1_000_000L)
        return pin to hash
    }

    fun formatFingerprintHex(hash: ByteArray): String =
        hash.joinToString(separator = "") { String.format("%02x", it) }

    fun formatFingerprintColon(hash: ByteArray): String =
        hash.joinToString(separator = ":") { String.format("%02X", it) }

    fun certInfoFromDer(certDer: ByteArray): TlsCertInfo {
        val (pin, hash) = derivePairingPin(certDer)
        return TlsCertInfo(
            pairingPin = pin,
            fingerprintHex = formatFingerprintHex(hash),
            fingerprintColon = formatFingerprintColon(hash),
        )
    }

    /**
     * Ensures the persistent Keystore TLS certificate exists and returns an initialized [SSLContext]
     * along with its 6-digit pairing PIN and SHA-256 fingerprint.
     */
    @Synchronized
    fun getOrCreateSslContext(): Pair<SSLContext, TlsCertInfo> {
        val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        if (!keyStore.containsAlias(KEY_ALIAS)) {
            generateKeystoreCert()
            keyStore.load(null)
        }

        val cert = keyStore.getCertificate(KEY_ALIAS) as? X509Certificate
            ?: throw IllegalStateException("AndroidKeyStore missing X509Certificate for $KEY_ALIAS")
        val privateKey = keyStore.getKey(KEY_ALIAS, null) as? PrivateKey
            ?: throw IllegalStateException("AndroidKeyStore missing PrivateKey for $KEY_ALIAS")
        val chain = keyStore.getCertificateChain(KEY_ALIAS)
            ?.mapNotNull { it as? X509Certificate }
            ?.toTypedArray()
            ?.takeIf { it.isNotEmpty() }
            ?: arrayOf(cert)

        val info = certInfoFromDer(cert.encoded)
        val keyManager = SingleKeyX509KeyManager(KEY_ALIAS, privateKey, chain)
        val sslContext = SSLContext.getInstance("TLS").apply {
            init(arrayOf(keyManager), null, null)
        }

        Log.i(TAG, "TLS identity ready (PIN=${info.pairingPin}, fp=${info.fingerprintHex.take(12)}...)")
        return sslContext to info
    }

    fun getOrCreateCertInfo(): TlsCertInfo = getOrCreateSslContext().second

    private fun generateKeystoreCert() {
        val notBefore = Date()
        val notAfter = Calendar.getInstance().apply {
            time = notBefore
            add(Calendar.YEAR, 20)
        }.time

        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY,
        )
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(
                KeyProperties.DIGEST_NONE,
                KeyProperties.DIGEST_SHA256,
                KeyProperties.DIGEST_SHA384,
                KeyProperties.DIGEST_SHA512,
            )
            .setCertificateSubject(X500Principal("CN=android-remote.local"))
            .setCertificateSerialNumber(BigInteger.valueOf(System.currentTimeMillis()))
            .setCertificateNotBefore(notBefore)
            .setCertificateNotAfter(notAfter)
            .build()

        val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, KEYSTORE_PROVIDER)
        kpg.initialize(spec)
        kpg.generateKeyPair()
        Log.i(TAG, "Generated persistent ECDSA P-256 TLS certificate ($KEY_ALIAS) in AndroidKeyStore")
    }

    private class SingleKeyX509KeyManager(
        private val alias: String,
        private val privateKey: PrivateKey,
        private val chain: Array<X509Certificate>,
    ) : X509ExtendedKeyManager() {

        private fun matchesEc(keyType: String?): Boolean =
            keyType != null && keyType.uppercase().startsWith("EC")

        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? =
            if (matchesEc(keyType)) arrayOf(alias) else null

        override fun chooseClientAlias(
            keyType: Array<out String>?,
            issuers: Array<out Principal>?,
            socket: Socket?,
        ): String? = if (keyType?.any { matchesEc(it) } == true) alias else null

        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? =
            if (matchesEc(keyType)) arrayOf(alias) else null

        override fun chooseServerAlias(
            keyType: String?,
            issuers: Array<out Principal>?,
            socket: Socket?,
        ): String? = if (matchesEc(keyType)) alias else null

        override fun chooseEngineServerAlias(
            keyType: String?,
            issuers: Array<out Principal>?,
            engine: SSLEngine?,
        ): String? = if (matchesEc(keyType)) alias else null

        override fun getCertificateChain(alias: String?): Array<X509Certificate>? =
            if (alias == this.alias) chain else null

        override fun getPrivateKey(alias: String?): PrivateKey? =
            if (alias == this.alias) privateKey else null
    }
}
