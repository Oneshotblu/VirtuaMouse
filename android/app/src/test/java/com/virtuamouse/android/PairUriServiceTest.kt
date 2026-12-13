package com.virtuamouse.android

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

/**
 * Protocol v1.6 (SpaceView): the QR may carry `svc`, the RFCOMM service UUID of the PC. Without it (VirtuaMouse for Windows,
 * QR codes made before) the phone keeps using the standard UUID. Unknown parameters must never break the parsing, because the
 * same rule is what lets an old phone (1.0.13) read a SpaceView QR.
 */
class PairUriServiceTest {

    private val svc = UUID.fromString("b2e7f0c4-3a91-4d58-8c16-5e9a7d2b4f03")
    private val pcId = UUID.fromString("8535b913-1111-4222-8333-444455556666")
    private val pub = Protocol.p256PublicBytes(Protocol.generateP256KeyPair().public)
    private val token = Protocol.randomBytes(16)

    private fun uri(service: UUID?) =
        Protocol.buildPairUri(pcId, "Casa di F&F", "00:11:22:33:44:55", pub, token, 1_900_000_000L, service)

    @Test
    fun theQrWithSvcGivesTheServiceUuidAndKeepsEveryOtherField() {
        val text = uri(svc)
        assertTrue(text, text.contains("&svc=$svc&exp="))
        val offer = Protocol.parsePairUri(text)
        assertEquals(svc, offer.serviceUuid)
        assertEquals(pcId, offer.pcId)
        assertEquals("Casa di F&F", offer.pcName)
        assertEquals("00:11:22:33:44:55", offer.btAddress)
        assertArrayEquals(pub, offer.pcPublicKey)
        assertArrayEquals(token, offer.token)
        assertEquals(1_900_000_000L, offer.expiresAt)
    }

    @Test
    fun theQrWithoutSvcStillPairsAndUsesTheStandardUuid() {
        val text = uri(null)
        assertTrue(text, !text.contains("svc="))
        val offer = Protocol.parsePairUri(text)
        assertNull(offer.serviceUuid)
        assertEquals(pcId, offer.pcId)
        assertEquals(UUID.fromString(Protocol.SERVICE_UUID), offer.serviceUuid ?: UUID.fromString(Protocol.SERVICE_UUID))
    }

    @Test
    fun anUnreadableSvcIsIgnoredAndUnknownParametersAreToo() {
        assertNull(Protocol.parsePairUri(uri(null) + "&svc=not-a-uuid").serviceUuid)
        assertNull(Protocol.parsePairUri(uri(null) + "&svc=").serviceUuid)
        val offer = Protocol.parsePairUri(uri(svc) + "&futuro=1&altro=%C3%A8")
        assertEquals(svc, offer.serviceUuid)
        assertEquals(pcId, offer.pcId)
    }

    @Test
    fun theOwnServiceUuidOfSpaceViewIsNotTheStandardOne() {
        assertNotEquals(Protocol.SERVICE_UUID, svc.toString())
    }

    @Test
    fun aRejectFromAnotherProgramOnThePcSaysSo() {
        assertEquals(
            "Ha risposto un altro programma sul PC (es. VirtuaMouse per Windows): chiudilo oppure aggiorna SpaceView",
            Protocol.rejectReasonText(Protocol.REJECT_WRONG_PC)
        )
    }
}
