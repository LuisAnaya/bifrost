package mx.xcv.bifrost

import android.content.Context
import org.bouncycastle.x509.X509V3CertificateGenerator
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date
import javax.security.auth.x500.X500Principal

/**
 * The app's single ADB identity: one RSA key pair and self-signed certificate,
 * generated once and persisted in private storage. Every device connection
 * (phone, TV, ad-hoc) presents this same identity, so each target is paired
 * exactly once with the app.
 */
object AdbIdentity {

    @Volatile
    private var initialized = false
    private lateinit var keyPair: KeyPair
    private lateinit var cert: Certificate

    @Synchronized
    fun init(context: Context) {
        if (initialized) return
        // Pairing (SPAKE2) needs Conscrypt's keying-material export, which the
        // platform module no longer exposes on Android 17. Register the
        // bundled provider first so the library picks it up.
        java.security.Security.insertProviderAt(org.conscrypt.Conscrypt.newProvider(), 1)

        val keyFile = File(context.filesDir, "adb_key.pk8")
        val certFile = File(context.filesDir, "adb_cert.der")
        if (keyFile.exists() && certFile.exists()) {
            val keyFactory = KeyFactory.getInstance("RSA")
            val privateKey = keyFactory.generatePrivate(PKCS8EncodedKeySpec(keyFile.readBytes()))
            val certFactory = CertificateFactory.getInstance("X.509")
            cert = certFactory.generateCertificate(certFile.inputStream())
            val publicKey = certFactory.generateCertificate(certFile.inputStream()).publicKey
            keyPair = KeyPair(publicKey, privateKey)
        } else {
            val generator = KeyPairGenerator.getInstance("RSA")
            generator.initialize(2048, SecureRandom())
            keyPair = generator.generateKeyPair()
            cert = makeSelfSigned(keyPair)
            keyFile.writeBytes(keyPair.private.encoded)
            certFile.writeBytes(cert.encoded)
        }
        initialized = true
    }

    private fun makeSelfSigned(pair: KeyPair): Certificate {
        val certGen = X509V3CertificateGenerator()
        val dn = X500Principal("CN=Bifrost")
        certGen.setSerialNumber(BigInteger.valueOf(System.currentTimeMillis()))
        certGen.setSubjectDN(dn)
        certGen.setIssuerDN(dn)
        certGen.setNotBefore(Date(System.currentTimeMillis() - 24L * 3600 * 1000))
        certGen.setNotAfter(Date(System.currentTimeMillis() + 10L * 365 * 24 * 3600 * 1000))
        certGen.setPublicKey(pair.public)
        certGen.setSignatureAlgorithm("SHA256WithRSAEncryption")
        return certGen.generate(pair.private)
    }

    fun privateKey(): PrivateKey {
        check(initialized) { "AdbIdentity not initialized" }
        return keyPair.private
    }

    /** Delete the persisted identity (panic command). Pairings on target
     * devices become useless without this key. */
    @Synchronized
    fun wipe(context: Context) {
        try {
            File(context.filesDir, "adb_key.pk8").delete()
            File(context.filesDir, "adb_cert.der").delete()
        } catch (e: Exception) {
            // files may be unavailable pre-unlock; nothing else to do
        }
        initialized = false
    }

    fun certificate(): Certificate {
        check(initialized) { "AdbIdentity not initialized" }
        return cert
    }
}
