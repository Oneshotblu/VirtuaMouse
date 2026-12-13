package com.virtuamouse.android

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * An app update restarts the process but keeps the app's private files and its Keystore key: the phone must come back with the
 * same identity and the same paired PCs ("restart" here = a new SecureStore on the same files and the same key).
 * And a state that cannot be read for a moment must never be overwritten, which used to force a new pairing.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class PairingSurvivesUpdateTest {

    @Before
    fun setUp() = TestEnv.reset()

    private fun restart(): SecureStore {
        val field = SecureStore::class.java.getDeclaredField("instance")
        field.isAccessible = true
        field.set(null, null)
        return SecureStore.get(TestEnv.app()).also { it.phoneIdentity() } // the state is read on first use
    }

    private fun prefs() = TestEnv.app().getSharedPreferences("virtuamouse_secure", Context.MODE_PRIVATE)

    private fun pc(id: String = "11111111-2222-3333-4444-555555555555") = PairedPc(
        pcId = java.util.UUID.fromString(id),
        pcName = "Office PC",
        btAddress = "AA:BB:CC:DD:EE:FF",
        pcPublicKey = ByteArray(65) { if (it == 0) 4 else (it % 250).toByte() },
        pairedAt = 1_000L,
        lastConnected = 2_000L,
    )

    @Test
    fun theIdentityAndThePairedPcsSurviveARestartOfTheProcess() {
        val before = SecureStore.get(TestEnv.app())
        val phoneId = before.phoneIdentity().phoneId
        before.savePairing(pc().copy(usbPort = 47811))

        val after = restart()
        assertEquals("ok", after.loadNote)
        assertEquals(phoneId, after.phoneIdentity().phoneId)
        assertEquals(listOf("Office PC"), after.pairedPcs().map { it.pcName })
        assertEquals(2_000L, after.pairedPcs().first().lastConnected)
        assertEquals("the USB port of the QR is kept", 47811, after.pairedPcs().first().usbPort)
    }

    @Test
    fun theWifiDirectChoicesOfOlderVersionsAreCleanedOut() {
        prefs().edit().putInt("link_mode_11111111-2222-3333-4444-555555555555", 1).putString("other", "kept").commit()
        SecureStore.get(TestEnv.app())
        assertFalse(prefs().all.keys.any { it.startsWith("link_mode_") })
        assertEquals("kept", prefs().getString("other", null))
    }

    @Test
    fun theServiceUuidOfAPcSurvivesARestartAndAPcWithoutOneStaysValid() {
        val svc = java.util.UUID.fromString("b2e7f0c4-3a91-4d58-8c16-5e9a7d2b4f03")
        val before = SecureStore.get(TestEnv.app())
        before.savePairing(pc().copy(serviceUuid = svc))
        before.savePairing(pc("99999999-2222-3333-4444-555555555555")) // paired before 1.0.17: no svc

        val after = restart()
        assertEquals(svc, after.findPc(pc().pcId)?.serviceUuid)
        assertEquals(2, after.pairedPcs().size)
        assertEquals(null, after.findPc(java.util.UUID.fromString("99999999-2222-3333-4444-555555555555"))?.serviceUuid)
    }

    @Test
    fun aStateThatCannotBeReadIsKeptOnDiskAndComesBackWhenItCanBeReadAgain() {
        val first = SecureStore.get(TestEnv.app())
        val phoneId = first.phoneIdentity().phoneId
        first.savePairing(pc())
        val good = prefs().getString("state", null)
        assertNotNull(good)

        // the Keystore (or the file) misbehaves at the next start
        prefs().edit().putString("state", "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA").commit()
        val broken = restart()
        assertTrue(broken.loadNote, broken.loadNote.startsWith("UNREADABLE"))
        assertTrue("works, as an unpaired phone", broken.pairedPcs().isEmpty())
        // nothing that is not a new pairing may touch the stored state
        broken.setPhoneName("Other name")
        broken.removePc(java.util.UUID.randomUUID())
        assertEquals("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", prefs().getString("state", null))

        // the next start reads it fine again: nothing was lost
        prefs().edit().putString("state", good).commit()
        val healed = restart()
        assertEquals("ok", healed.loadNote)
        assertEquals(phoneId, healed.phoneIdentity().phoneId)
        assertEquals(1, healed.pairedPcs().size)
    }

    @Test
    fun aNewPairingMayReplaceAStateThatIsReallyGone() {
        SecureStore.get(TestEnv.app()).savePairing(pc())
        prefs().edit().putString("state", "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA").commit()
        val broken = restart()
        val temporaryId = broken.phoneIdentity().phoneId
        broken.savePairing(pc("99999999-2222-3333-4444-555555555555"))

        val after = restart()
        assertEquals("ok", after.loadNote)
        assertEquals("the identity used for the new pairing is the one kept", temporaryId, after.phoneIdentity().phoneId)
        assertEquals(1, after.pairedPcs().size)
        assertEquals("the old pairing is gone with the old state", "99999999-2222-3333-4444-555555555555", after.pairedPcs().first().pcId.toString())
    }
}
