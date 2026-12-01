package com.callagent.gateway.net

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyFactory
import java.security.KeyPair
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/** The sealed code format shared by Homura, Madoka and SoulGem's docs/mesh.md. */
class NodePairingSealTest {
    // Produced by an independent implementation of the documented format.
    private val requestId = "3f0c8a52-6a51-4d3e-9a43-0f1d2c7b9e11"
    private val clientKey = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAE3DKn04zpgY96JOmpJ0NzMSxHAa/NUTuUVvAIgRQ0w0LvQcOn7X40M6r6FjksnzciYjtOpt3Flv4SkacEvcGDAQ=="
    private val clientPrivate = "MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQgosjhlPTkAsxuXdGCwfCpaiqU4iqIUye5gP9/CduR6DKhRANCAATcMqfTjOmBj3ok6aknQ3MxLEcBr81RO5RW8AiBFDTDQu9Bw6ftfjQzqvoWOSyfNyJiO06m3cWW/hKRpwS9wYMB"
    private val sealed = "v1.MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEdzh6hfbr3Cdc8GKz51CFcbKl8oDOFWs_340WeEUKHhgU8Op2Go7maVcDa2hb6EtswgCV4KkrqiWAjdH4XKGQRw.SHh2rKlRk2Icyq3A.-OyMP7jeJR_Il-_zTVyLFReX4RYjR-qOLPzpM2-qf_pEBgcYGaf7iuTwmmRHNHSnqVNJIAFDpC-MbtwG61o9nZOat5n1cDCF1vmQH4mtxJNV4WEGLMeF1TabWTm2JWCmzJKCEmvCuQ"

    private fun fixtureKeys(): KeyPair {
        val factory = KeyFactory.getInstance("EC")
        return KeyPair(
            factory.generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(clientKey))),
            factory.generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(clientPrivate))))
    }

    @Test fun opensTheReferenceVector() {
        val clear = String(NodePairingSeal.open(fixtureKeys(), requestId, sealed), Charsets.UTF_8)
        assertEquals("""{"pairing_code": "fixture-code-0123456789abcdef", "expires_at": "2099-01-01T00:00:00Z"}""", clear)
    }

    @Test fun sealsWhatTheClientOpens() {
        val keys = NodePairingSeal.newKeyPair()
        val message = "pairing-code".toByteArray()
        val first = NodePairingSeal.seal(NodePairingSeal.publicKeyText(keys), requestId, message)
        val second = NodePairingSeal.seal(NodePairingSeal.publicKeyText(keys), requestId, message)
        assertNotEquals("a fresh key and iv every time", first, second)
        assertTrue(first.startsWith("v1."))
        assertArrayEquals(message, NodePairingSeal.open(keys, requestId, first))
        assertArrayEquals(message, NodePairingSeal.open(keys, requestId, second))
    }

    @Test fun anotherRequestOrKeyCannotOpenIt() {
        val keys = NodePairingSeal.newKeyPair()
        val sealedHere = NodePairingSeal.seal(NodePairingSeal.publicKeyText(keys), requestId, "x".toByteArray())
        listOf<() -> Unit>(
            { NodePairingSeal.open(keys, "another-request", sealedHere) },
            { NodePairingSeal.open(NodePairingSeal.newKeyPair(), requestId, sealedHere) },
            { NodePairingSeal.open(keys, requestId, sealedHere.replaceAfterLast('.', "AAAA")) },
            { NodePairingSeal.open(keys, requestId, "v2.a.b.c") }
        ).forEach { attempt ->
            assertTrue(runCatching { attempt() }.exceptionOrNull() is NodePairingSeal.SealException)
        }
    }
}
