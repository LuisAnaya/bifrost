package mx.xcv.bifrost

import android.content.Context
import android.system.Os
import org.bouncycastle.x509.X509V3CertificateGenerator
import java.io.File
import java.io.FileOutputStream
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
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
    @Volatile private var keyPair: KeyPair? = null
    @Volatile private var cert: Certificate? = null

    private const val KEYSTORE_ALIAS = "bifrost_adb_identity_v1"
    private val ENCRYPTED_MAGIC = byteArrayOf(0x42, 0x46, 0x41, 0x31)

    @Synchronized
    fun init(context: Context) {
        if (initialized) return
        // Pairing (SPAKE2) needs Conscrypt's keying-material export, which the
        // platform module no longer exposes on Android 17. Register the
        // bundled provider first so the library picks it up.
        if (java.security.Security.getProvider("Conscrypt") == null) {
            java.security.Security.insertProviderAt(
                org.conscrypt.Conscrypt.newProvider(), 1
            )
        }

        val keyFile = File(context.filesDir, "adb_key.pk8")
        val certFile = File(context.filesDir, "adb_cert.der")
        if (keyFile.exists() && certFile.exists()) {
            val storedKey = keyFile.readBytes()
            val privateKeyBytes = if (isEncrypted(storedKey)) {
                try {
                    decryptKey(storedKey)
                } catch (e: Exception) {
                    // The Keystore wrapping key can be invalidated by a
                    // lock-screen/security reset or restored app data. The
                    // encrypted identity is then unrecoverable: rotate it
                    // explicitly rather than leaving init permanently stuck.
                    android.util.Log.w(
                        "AdbIdentity",
                        "Stored ADB identity key is unavailable; generating a new identity and requiring re-pairing",
                        e
                    )
                    val keyRemoved = !keyFile.exists() || keyFile.delete()
                    val certRemoved = !certFile.exists() || certFile.delete()
                    if (!keyRemoved || !certRemoved) {
                        throw IllegalStateException(
                            "could not remove invalidated ADB identity files; refusing to reuse them"
                        )
                    }
                    try {
                        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                            .deleteEntry(KEYSTORE_ALIAS)
                    } catch (_: Exception) { }
                    init(context)
                    return
                }
            } else {
                val encrypted = encryptKey(storedKey)
                val temp = File(context.filesDir, "adb_key.pk8.enc.tmp")
                temp.writeBytes(encrypted)
                try {
                    Os.rename(temp.absolutePath, keyFile.absolutePath)
                } catch (e: Exception) {
                    temp.delete()
                    throw IllegalStateException("could not migrate ADB identity key", e)
                }
                storedKey
            }
            val keyFactory = KeyFactory.getInstance("RSA")
            val privateKey = keyFactory.generatePrivate(
                PKCS8EncodedKeySpec(privateKeyBytes)
            )
            val certFactory = CertificateFactory.getInstance("X.509")
            val certificate = certFile.inputStream().use {
                certFactory.generateCertificate(it)
            }
            cert = certificate
            keyPair = KeyPair(certificate.publicKey, privateKey)
        } else {
            val generator = KeyPairGenerator.getInstance("RSA")
            generator.initialize(2048, SecureRandom())
            val generated = generator.generateKeyPair()
            val generatedCert = makeSelfSigned(generated)
            val encryptedKey = encryptKey(generated.private.encoded)
            val temp = File(context.filesDir, "adb_key.pk8.enc.tmp")
            temp.writeBytes(encryptedKey)
            try {
                    Os.rename(temp.absolutePath, keyFile.absolutePath)
                } catch (e: Exception) {
                temp.delete()
                throw IllegalStateException("could not persist encrypted ADB identity key", e)
            }
            certFile.writeBytes(generatedCert.encoded)
            keyPair = generated
            cert = generatedCert
        }
        initialized = true
    }

    private fun isEncrypted(bytes: ByteArray): Boolean =
        bytes.size >= ENCRYPTED_MAGIC.size + 12 + 16 &&
            ENCRYPTED_MAGIC.indices.all { bytes[it] == ENCRYPTED_MAGIC[it] }

    private fun keystoreKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getEntry(KEYSTORE_ALIAS, null) as? KeyStore.SecretKeyEntry)
            ?.secretKey?.let { return it }
        val generator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore"
        )
        generator.init(
            KeyGenParameterSpec.Builder(
                KEYSTORE_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }

    private fun encryptKey(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, keystoreKey())
        return ENCRYPTED_MAGIC + cipher.iv + cipher.doFinal(plain)
    }

    private fun decryptKey(blob: ByteArray): ByteArray {
        require(isEncrypted(blob)) { "invalid encrypted ADB key" }
        val ivStart = ENCRYPTED_MAGIC.size
        val iv = blob.copyOfRange(ivStart, ivStart + 12)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE, keystoreKey(), GCMParameterSpec(128, iv)
        )
        return cipher.doFinal(blob.copyOfRange(ivStart + 12, blob.size))
    }

    private fun makeSelfSigned(pair: KeyPair): Certificate {
        val certGen = X509V3CertificateGenerator()
        val dn = X500Principal("CN=Bifrost")
        certGen.setSerialNumber(BigInteger(128, SecureRandom()))
        certGen.setSubjectDN(dn)
        certGen.setIssuerDN(dn)
        certGen.setNotBefore(Date(System.currentTimeMillis() - 24L * 3600 * 1000))
        certGen.setNotAfter(Date(System.currentTimeMillis() + 10L * 365 * 24 * 3600 * 1000))
        certGen.setPublicKey(pair.public)
        certGen.setSignatureAlgorithm("SHA256WithRSAEncryption")
        return certGen.generate(pair.private)
    }

    @Synchronized
    fun privateKey(): PrivateKey {
        check(initialized) { "AdbIdentity not initialized" }
        return keyPair?.private ?: error("ADB identity unavailable")
    }

    /** Delete the persisted identity (panic command). Pairings on target
     * devices become useless without this key. */
    @Synchronized
    fun wipe(context: Context) {
        try {
            for (name in listOf("adb_key.pk8", "adb_cert.der", "adb_key.pk8.enc.tmp")) {
                val file = File(context.filesDir, name)
                if (file.isFile) {
                    val random = ByteArray(file.length().coerceAtMost(1024 * 1024).toInt())
                    SecureRandom().nextBytes(random)
                    FileOutputStream(file, false).use {
                        it.write(random)
                        it.fd.sync()
                    }
                    file.delete()
                }
            }
        } catch (e: Exception) {
            // files may be unavailable pre-unlock; continue clearing memory
        }
        try {
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                .deleteEntry(KEYSTORE_ALIAS)
        } catch (_: Exception) {
            // The file is already gone; a stale wrapping key is unusable.
        }
        keyPair = null
        cert = null
        initialized = false
    }

    @Synchronized
    fun certificate(): Certificate {
        check(initialized) { "AdbIdentity not initialized" }
        return cert ?: error("ADB identity unavailable")
    }
}
