package com.callagent.gateway.net

import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The sealed pairing code of a remote node re-pairing (node_pairing_v1),
 * shared by Homura (seals) and Madoka (opens); see SoulGem docs/mesh.md.
 *
 * `v1.<epk>.<iv>.<ct>`, each part Base64URL without padding: epk is the
 * sealer's one-time P-256 public key (SPKI); the AES-256-GCM key is
 * HKDF-SHA256(ECDH x-coordinate, salt = SHA-256(client SPKI),
 * info = "mahogsm-node-pairing-v1:" + request id); the AAD is the request id.
 * The relaying node only ever sees this ciphertext.
 */
object NodePairingSeal {
    private const val VERSION = "v1"
    private const val INFO = "mahogsm-node-pairing-v1:"
    private val url = Base64.getUrlEncoder().withoutPadding()
    private val urlDecoder = Base64.getUrlDecoder()

    class SealException(message: String, cause: Throwable? = null) : Exception(message, cause)

    fun newKeyPair(): KeyPair = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()

    /** The public half as sent in `client_key`: standard Base64 of its SPKI. */
    fun publicKeyText(keys: KeyPair): String = Base64.getEncoder().encodeToString(keys.public.encoded)

    fun seal(clientKey: String, requestId: String, plaintext: ByteArray): String {
        val clientSpki = try { Base64.getDecoder().decode(clientKey) } catch (e: IllegalArgumentException) { throw SealException("client key", e) }
        val client = publicKey(clientSpki)
        val ephemeral = newKeyPair()
        val key = derive(ephemeral, client, clientSpki, requestId)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
        cipher.updateAAD(requestId.toByteArray(Charsets.UTF_8))
        val sealed = cipher.doFinal(plaintext)
        return listOf(VERSION, url.encodeToString(ephemeral.public.encoded), url.encodeToString(cipher.iv), url.encodeToString(sealed))
            .joinToString(".")
    }

    fun open(keys: KeyPair, requestId: String, sealed: String): ByteArray {
        val parts = sealed.split('.')
        if (parts.size != 4 || parts[0] != VERSION) throw SealException("unknown format")
        try {
            val epk = publicKey(urlDecoder.decode(parts[1]))
            val iv = urlDecoder.decode(parts[2])
            if (iv.size != 12) throw SealException("iv")
            val key = derive(keys, epk, keys.public.encoded, requestId)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
            cipher.updateAAD(requestId.toByteArray(Charsets.UTF_8))
            return cipher.doFinal(urlDecoder.decode(parts[3]))
        } catch (e: SealException) {
            throw e
        } catch (e: Exception) {
            throw SealException("cannot open", e)
        }
    }

    private fun publicKey(spki: ByteArray): PublicKey =
        try { KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(spki)) } catch (e: Exception) { throw SealException("public key", e) }

    private fun derive(own: KeyPair, peer: PublicKey, clientSpki: ByteArray, requestId: String): ByteArray {
        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(own.private)
        agreement.doPhase(peer, true)
        val shared = agreement.generateSecret()
        val salt = MessageDigest.getInstance("SHA-256").digest(clientSpki)
        val prk = hmac(salt, shared)
        return hmac(prk, (INFO + requestId).toByteArray(Charsets.UTF_8) + byteArrayOf(1)).copyOf(32)
    }

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(data)
}
