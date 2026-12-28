package mx.xcv.bifrost

import android.content.Context
import android.util.Base64
import org.json.JSONObject
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * End-to-end encryption for the cloud relay: AES-256-GCM envelopes of the
 * form { "enc": { "v": 1, "nonce": "<b64>", "ct": "<b64>" } }.
 *
 * The key is a 32-byte secret shared only by this app and the agent's
 * client. It is never sent to the relay (the relay authenticates with the
 * bridge token and stores only ciphertext), so a relay or database
 * compromise exposes neither commands nor results, screenshots included.
 * Interop with the Python `cryptography` AESGCM implementation used by
 * the agent client was verified byte for byte on 2026-12-12.
 */
object RelayCrypto {

    fun key(context: Context): ByteArray? {
        val b64 = Connections.relayKey(context)
        if (b64.isBlank()) return null
        return try {
            val raw = Base64.decode(b64, Base64.DEFAULT)
            if (raw.size == 32) raw else null
        } catch (e: Exception) {
            null
        }
    }

    fun hasKey(context: Context): Boolean = key(context) != null

    fun encrypt(context: Context, plaintext: String): JSONObject? {
        val key = key(context) ?: return null
        val nonce = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        val ct = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        return JSONObject()
            .put("v", 1)
            .put("nonce", Base64.encodeToString(nonce, Base64.NO_WRAP))
            .put("ct", Base64.encodeToString(ct, Base64.NO_WRAP))
    }

    fun decrypt(context: Context, envelope: JSONObject): String? {
        val key = key(context) ?: return null
        return try {
            if (envelope.optInt("v", -1) != 1) return null
            val nonce = Base64.decode(envelope.getString("nonce"), Base64.DEFAULT)
            if (nonce.size != 12) return null
            val ct = Base64.decode(envelope.getString("ct"), Base64.DEFAULT)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        } catch (e: Exception) {
            null
        }
    }
}
