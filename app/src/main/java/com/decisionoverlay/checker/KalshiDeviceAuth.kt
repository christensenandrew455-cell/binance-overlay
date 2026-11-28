package com.decisionoverlay.checker

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.UUID

/**
 * The password is used once to enroll this phone, and is never stored locally.
 * The phone's signing key is non-exportable from Android Keystore; the server
 * certifies its public key using the Vercel-only `password` variable.
 */
internal class KalshiDeviceAuth(private val context: Context) {
    companion object {
        private const val ALIAS = "kalshi_trading_device_v1"
        private const val PREFS = "kalshi_device_authorization"
        private const val TOKEN = "signed_device_ticket"
        private const val FLAGS = Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
    }

    private fun store(): KeyStore =
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    fun registered(): Boolean =
        !context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(TOKEN, null).isNullOrEmpty() &&
            store().containsAlias(ALIAS)

    fun publicKey(): String {
        val ks = store()
        val existing = ks.getCertificate(ALIAS)?.publicKey
        val key = if (existing != null) existing else {
            val generator = KeyPairGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
            generator.initialize(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    .setDigests(KeyProperties.DIGEST_SHA256)
                    .build())
            generator.generateKeyPair().public
        }
        return Base64.encodeToString(key.encoded, FLAGS)
    }

    fun saveTicket(ticket: String) {
        require(ticket.isNotEmpty() && ticket.length <= 4096)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(TOKEN, ticket).apply()
    }

    fun sign(payload: JSONObject) {
        val ticket = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(TOKEN, null) ?: error("DEVICE_AUTH_REQUIRED")
        require(store().containsAlias(ALIAS)) { "DEVICE_AUTH_REQUIRED" }
        val time = System.currentTimeMillis()
        val nonce = UUID.randomUUID().toString()
        val action = payload.getString("action")
        val content = listOf(
            "KALSHI_DEVICE_V1", time.toString(), nonce, action,
            payload.optString("ticker", ""),
            payload.optString("outcome", ""),
            if (payload.has("count")) payload.getInt("count").toString() else "",
            payload.optString("orderId", "")
        ).joinToString("\n")
        val key = store().getKey(ALIAS, null) as PrivateKey
        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(key)
        signer.update(content.toByteArray(Charsets.UTF_8))
        val signature = Base64.encodeToString(signer.sign(), FLAGS)
        payload.put("deviceTicket", ticket)
            .put("deviceTime", time)
            .put("deviceNonce", nonce)
            .put("deviceSignature", signature)
    }
}
