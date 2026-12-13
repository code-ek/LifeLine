package com.lifeline.app.noise

import com.lifeline.app.noise.southernstorm.protocol.Noise
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PqNoiseHybridTest {
    private data class TestIdentity(
        val privateKey: ByteArray,
        val publicKey: ByteArray,
        val peerID: String
    )

    private val managers = mutableListOf<NoiseSessionManager>()

    @After
    fun tearDown() {
        managers.forEach(NoiseSessionManager::shutdown)
    }

    @Test
    fun `default handshake uses Hybrid Post-Quantum ML-KEM-768 plus X25519`() {
        val alice = identity()
        val bob = identity()
        val aliceMgr = manager(alice)
        val bobMgr = manager(bob)

        val msg1 = aliceMgr.initiateHandshake(bob.peerID)!!
        assertTrue("Msg 1 must carry PQ frame header", NoiseHandshakeFrame.isPqFrame(msg1))
        assertEquals(NoiseSuite.PQ_XXHFS_MLKEM768.message1Size + NoiseHandshakeFrame.HEADER_SIZE, msg1.size)

        val msg2 = bobMgr.processHandshakeMessage(alice.peerID, msg1)!!
        assertTrue("Msg 2 must carry PQ frame header", NoiseHandshakeFrame.isPqFrame(msg2))
        assertEquals(NoiseSuite.PQ_XXHFS_MLKEM768.message2Size + NoiseHandshakeFrame.HEADER_SIZE, msg2.size)

        val res3 = aliceMgr.processHandshakeMessageWithResult(bob.peerID, msg2)
        assertTrue(res3.establishedNow)
        assertTrue(res3.isPostQuantum)
        val msg3 = res3.response!!
        assertEquals(NoiseSuite.PQ_XXHFS_MLKEM768.message3Size + NoiseHandshakeFrame.HEADER_SIZE, msg3.size)

        val bobFinal = bobMgr.processHandshakeMessageWithResult(alice.peerID, msg3)
        assertNull(bobFinal.response)
        assertTrue(bobFinal.establishedNow)
        assertTrue(bobFinal.isPostQuantum)

        assertTrue(aliceMgr.isSessionPostQuantum(bob.peerID))
        assertTrue(bobMgr.isSessionPostQuantum(alice.peerID))
        assertArrayEquals(aliceMgr.getHandshakeHash(bob.peerID), bobMgr.getHandshakeHash(alice.peerID))

        val pt = "Emergency SOS: bridge out at km 14".toByteArray()
        val ct = aliceMgr.encrypt(pt, bob.peerID)
        assertArrayEquals(pt, bobMgr.decrypt(ct, alice.peerID))

        val reply = "Copy, rescue team en route".toByteArray()
        val replyCt = bobMgr.encrypt(reply, alice.peerID)
        assertArrayEquals(reply, aliceMgr.decrypt(replyCt, bob.peerID))
    }

    @Test
    fun `pinned post-quantum peer rejects classical downgrade attack`() {
        val alice = identity()
        val bob = identity()
        val aliceMgr = manager(alice)
        val bobMgr = manager(bob)

        completeHandshake(aliceMgr, alice.peerID, bobMgr, bob.peerID)
        assertTrue(bobMgr.isPeerPinnedPostQuantum(alice.peerID))

        val legacyAlice = NoiseSessionManager(
            localStaticPrivateKey = alice.privateKey,
            localStaticPublicKey = alice.publicKey,
            localPeerID = alice.peerID,
            defaultSuite = NoiseSuite.CLASSIC_XX
        ).also { managers += it }

        val classicalMsg1 = legacyAlice.initiateHandshake(bob.peerID)!!
        assertFalse(NoiseHandshakeFrame.isPqFrame(classicalMsg1))

        assertThrows(NoiseSessionError.PostQuantumDowngradeRejected::class.java) {
            bobMgr.processHandshakeMessageWithResult(alice.peerID, classicalMsg1)
        }
    }

    @Test
    fun `legacy classical peer can still connect when peer is not PQ-pinned`() {
        val legacyAlice = identity()
        val pqBob = identity()
        val aliceMgr = NoiseSessionManager(
            localStaticPrivateKey = legacyAlice.privateKey,
            localStaticPublicKey = legacyAlice.publicKey,
            localPeerID = legacyAlice.peerID,
            defaultSuite = NoiseSuite.CLASSIC_XX
        ).also { managers += it }
        val bobMgr = manager(pqBob)

        val msg1 = aliceMgr.initiateHandshake(pqBob.peerID)!!
        assertEquals(32, msg1.size)
        val msg2 = bobMgr.processHandshakeMessage(legacyAlice.peerID, msg1)!!
        val msg3 = aliceMgr.processHandshakeMessage(pqBob.peerID, msg2)!!
        assertNull(bobMgr.processHandshakeMessage(legacyAlice.peerID, msg3))

        assertTrue(bobMgr.hasEstablishedSession(legacyAlice.peerID))
        assertFalse(bobMgr.isSessionPostQuantum(legacyAlice.peerID))

        val pt = "legacy hello".toByteArray()
        assertArrayEquals(pt, bobMgr.decrypt(aliceMgr.encrypt(pt, pqBob.peerID), legacyAlice.peerID))
    }

    @Test
    fun `replay protection rejects duplicate nonce 0 and allows out-of-order within window`() {
        val alice = identity()
        val bob = identity()
        val aliceMgr = manager(alice)
        val bobMgr = manager(bob)
        completeHandshake(aliceMgr, alice.peerID, bobMgr, bob.peerID)

        val ct0 = aliceMgr.encrypt("msg-0".toByteArray(), bob.peerID)
        val ct1 = aliceMgr.encrypt("msg-1".toByteArray(), bob.peerID)
        val ct2 = aliceMgr.encrypt("msg-2".toByteArray(), bob.peerID)

        // Deliver out of order: 2, then 0, then 1
        assertArrayEquals("msg-2".toByteArray(), bobMgr.decrypt(ct2, alice.peerID))
        assertArrayEquals("msg-0".toByteArray(), bobMgr.decrypt(ct0, alice.peerID))
        assertArrayEquals("msg-1".toByteArray(), bobMgr.decrypt(ct1, alice.peerID))

        // Replaying nonce 0 must fail
        assertThrows(SessionError.DecryptionFailed::class.java) {
            bobMgr.decrypt(ct0, alice.peerID)
        }
    }

    private fun completeHandshake(
        initiator: NoiseSessionManager,
        initiatorPeerID: String,
        responder: NoiseSessionManager,
        responderPeerID: String
    ) {
        val m1 = initiator.initiateHandshake(responderPeerID)!!
        val m2 = responder.processHandshakeMessage(initiatorPeerID, m1)!!
        val m3 = initiator.processHandshakeMessage(responderPeerID, m2)!!
        assertNull(responder.processHandshakeMessage(initiatorPeerID, m3))
    }

    private fun manager(identity: TestIdentity): NoiseSessionManager = NoiseSessionManager(
        localStaticPrivateKey = identity.privateKey,
        localStaticPublicKey = identity.publicKey,
        localPeerID = identity.peerID
    ).also { managers += it }

    private fun identity(): TestIdentity {
        val dh = Noise.createDH("25519")
        return try {
            dh.generateKeyPair()
            val priv = ByteArray(32)
            val pub = ByteArray(32)
            dh.getPrivateKey(priv, 0)
            dh.getPublicKey(pub, 0)
            TestIdentity(priv, pub, NoisePeerIdentity.derivePeerID(pub)!!)
        } finally {
            dh.destroy()
        }
    }
}
