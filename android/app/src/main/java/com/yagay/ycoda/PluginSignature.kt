package com.yagay.ycoda

import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Base64

internal object PluginSignature {
    const val FILE = "coda.sig.json"

    fun digest(files: Map<String, ByteArray>): String {
        val index = files.entries.asSequence()
            .filter { (path) -> path != FILE && path.split('/').none { it.startsWith('.') } }
            .map { (path, data) -> "$path\u0000${hash(data)}" }
            .sortedBy { Normalizer.normalize(it, Normalizer.Form.NFC) }
            .joinToString("\n")
        return hash(index.encodeToByteArray())
    }

    fun verify(files: Map<String, ByteArray>, encodedKey: String, encodedSignature: String): String? {
        val key: ByteArray
        val signature: ByteArray
        try {
            val decoder = Base64.getDecoder()
            key = decoder.decode(encodedKey)
            signature = decoder.decode(encodedSignature)
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (key.size != 32 || signature.size != 64) return null
        val message = digest(files).encodeToByteArray()
        val verifier = Ed25519Signer()
        verifier.init(false, Ed25519PublicKeyParameters(key, 0))
        verifier.update(message, 0, message.size)
        return if (verifier.verifySignature(signature)) hash(key) else null
    }

    private fun hash(data: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(data).toHexString()
}
