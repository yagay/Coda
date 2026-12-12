package com.yagay.ycoda

import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Base64

class PluginSignatureTest {
    @Test fun verifiesCodaDigestAndRejectsTampering() {
        val files = mapOf("plugin.json" to "{}".encodeToByteArray(), "index.js" to "hello".encodeToByteArray())
        val digest = "9fc50470ee55ec25e828f1234c5bb9b4b62886d511255f1e34cdee81bd154225"
        assertEquals(digest, PluginSignature.digest(files))
        val privateKey = Ed25519PrivateKeyParameters(ByteArray(32) { it.toByte() }, 0)
        val publicKey = privateKey.generatePublicKey().encoded
        val message = digest.encodeToByteArray()
        val signer = Ed25519Signer().apply {
            init(true, privateKey)
            update(message, 0, message.size)
        }
        val key = Base64.getEncoder().encodeToString(publicKey)
        val signature = Base64.getEncoder().encodeToString(signer.generateSignature())
        assertEquals(64, PluginSignature.verify(files, key, signature)?.length)
        assertNull(PluginSignature.verify(files + ("index.js" to "tampered".encodeToByteArray()), key, signature))
        assertNull(PluginSignature.verify(files, key, "invalid"))
    }
}
