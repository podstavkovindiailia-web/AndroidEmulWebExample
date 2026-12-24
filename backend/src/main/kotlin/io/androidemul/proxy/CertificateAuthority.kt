package io.androidemul.proxy

import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.ExtendedKeyUsage
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.asn1.x509.KeyPurposeId
import org.bouncycastle.asn1.x509.KeyUsage
import org.bouncycastle.cert.X509v3CertificateBuilder
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509ExtensionUtils
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.math.BigInteger
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.Date
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.ExtendedSSLSession
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedKeyManager

/**
 * The CA that signs certificates for intercepted hosts. It is generated on the first start, unique for every installation,
 * and its private key never leaves [dir].
 */
class CertificateAuthority(dir: Path) {
    private val caKey: PrivateKey
    val certificate: X509Certificate

    /** All hosts share one key pair: only the certificate differs. */
    private val leafKeys: KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private val leaves = ConcurrentHashMap<String, X509Certificate>()
    private val contexts = ConcurrentHashMap<String, SSLContext>()

    init {
        val file = dir.resolve("ca.p12")
        val store = KeyStore.getInstance("PKCS12")
        if (Files.exists(file)) {
            Files.newInputStream(file).use { store.load(it, PASSWORD) }
        } else {
            Files.createDirectories(dir)
            val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
            store.load(null, PASSWORD)
            store.setKeyEntry(ALIAS, keys.private, PASSWORD, arrayOf(createCa(keys)))
            Files.deleteIfExists(file)
            runCatching { Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))) }
                .recover { Files.createFile(file) } // Windows
                .getOrThrow()
            Files.newOutputStream(file).use { store.store(it, PASSWORD) }
        }
        caKey = store.getKey(ALIAS, PASSWORD) as PrivateKey
        certificate = store.getCertificate(ALIAS) as X509Certificate
    }

    val pem: String =
        "-----BEGIN CERTIFICATE-----\n" + Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(certificate.encoded) +
            "\n-----END CERTIFICATE-----\n"

    /** File name Android expects in the system store: `openssl x509 -subject_hash_old` + ".0". */
    val androidFileName: String = MessageDigest.getInstance("MD5").digest(certificate.subjectX500Principal.encoded).let { md5 ->
        "%02x%02x%02x%02x.0".format(md5[3], md5[2], md5[1], md5[0])
    }

    /** TLS server context for a tunnel to [connectHost]; the certificate follows SNI if the client sends it. */
    fun serverContext(connectHost: String): SSLContext = contexts.computeIfAbsent(connectHost.lowercase()) { host ->
        SSLContext.getInstance("TLS").apply { init(arrayOf(LeafKeyManager(host)), null, null) }
    }

    fun leaf(host: String): X509Certificate = leaves.computeIfAbsent(host.lowercase(), ::createLeaf)

    private fun createCa(keys: KeyPair): X509Certificate {
        // a unique name: two installations must not clash on one device
        val name = X500Name("CN=Android Emul Web CA ${BigInteger(32, random).toString(16)},O=Android Emul Web")
        val ext = JcaX509ExtensionUtils()
        val builder = JcaX509v3CertificateBuilder(name, serial(), inDays(-1), inDays(3650), name, keys.public)
            .addExtension(Extension.basicConstraints, true, BasicConstraints(true))
            .addExtension(Extension.keyUsage, true, KeyUsage(KeyUsage.keyCertSign or KeyUsage.cRLSign))
            .addExtension(Extension.subjectKeyIdentifier, false, ext.createSubjectKeyIdentifier(keys.public))
        return sign(builder, keys.private)
    }

    private fun createLeaf(host: String): X509Certificate {
        val ext = JcaX509ExtensionUtils()
        val san = GeneralName(if (isIpLiteral(host)) GeneralName.iPAddress else GeneralName.dNSName, host)
        // the subject is optional when SAN is present; CN is limited to 64 characters
        val subject = X500Name("CN=" + if (host.length <= 64 && !host.contains(Regex("[^A-Za-z0-9.:*_-]"))) host else "intercepted")
        val issuer = X500Name.getInstance(certificate.subjectX500Principal.encoded)
        val builder = JcaX509v3CertificateBuilder(issuer, serial(), inDays(-1), inDays(365), subject, leafKeys.public)
            .addExtension(Extension.basicConstraints, true, BasicConstraints(false))
            .addExtension(Extension.keyUsage, true, KeyUsage(KeyUsage.digitalSignature))
            .addExtension(Extension.extendedKeyUsage, false, ExtendedKeyUsage(KeyPurposeId.id_kp_serverAuth))
            .addExtension(Extension.subjectAlternativeName, false, GeneralNames(san))
            .addExtension(Extension.authorityKeyIdentifier, false, ext.createAuthorityKeyIdentifier(certificate))
        return sign(builder, caKey)
    }

    private fun sign(builder: X509v3CertificateBuilder, key: PrivateKey): X509Certificate =
        JcaX509CertificateConverter().getCertificate(builder.build(JcaContentSignerBuilder("SHA256withRSA").build(key)))

    private fun serial() = BigInteger(120, random).add(BigInteger.ONE)

    private fun inDays(days: Long): Date = Date.from(Instant.now().plus(Duration.ofDays(days)))

    /** The alias is the host name. */
    private inner class LeafKeyManager(private val connectHost: String) : X509ExtendedKeyManager() {
        override fun chooseServerAlias(keyType: String, issuers: Array<Principal>?, socket: Socket?): String? =
            alias(keyType, (socket as? SSLSocket)?.handshakeSession)

        override fun chooseEngineServerAlias(keyType: String, issuers: Array<Principal>?, engine: SSLEngine?): String? =
            alias(keyType, engine?.handshakeSession)

        private fun alias(keyType: String, session: SSLSession?): String? {
            if (!keyType.startsWith("EC")) return null
            val sni = (session as? ExtendedSSLSession)?.requestedServerNames?.filterIsInstance<SNIHostName>()?.firstOrNull()?.asciiName
            return sni ?: connectHost
        }

        override fun getCertificateChain(alias: String): Array<X509Certificate> = arrayOf(leaf(alias), certificate)
        override fun getPrivateKey(alias: String): PrivateKey = leafKeys.private
        override fun getServerAliases(keyType: String, issuers: Array<Principal>?): Array<String> = arrayOf(connectHost)
        override fun getClientAliases(keyType: String, issuers: Array<Principal>?): Array<String>? = null
        override fun chooseClientAlias(keyType: Array<String>, issuers: Array<Principal>?, socket: Socket?): String? = null
    }

    companion object {
        private const val ALIAS = "ca"
        /** PKCS12 needs one; the file is protected by its permissions. */
        private val PASSWORD = "android-emul-web".toCharArray()
        private val random = SecureRandom()

        fun isIpLiteral(host: String) = host.contains(':') || Regex("\\d{1,3}(\\.\\d{1,3}){3}").matches(host)
    }
}
