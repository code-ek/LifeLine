package com.lifeline.app.noise

import android.util.Log
import com.lifeline.app.noise.southernstorm.protocol.*

/**
 * Individual Noise session for a specific peer.
 *
 * Supports Hybrid Post-Quantum Noise (Noise_XXhfs_25519+MLKEM768_ChaChaPoly_SHA256) as the
 * default baseline suite, with optional legacy Noise_XX_25519_ChaChaPoly_SHA256 compatibility.
 */
class NoiseSession(
    private val peerID: String,
    private val isInitiator: Boolean,
    private val localStaticPrivateKey: ByteArray,
    private val localStaticPublicKey: ByteArray,
    val suite: NoiseSuite = NoiseSuite.DEFAULT
) {

    companion object {
        private const val TAG = "NoiseSession"
        private const val NOISE_XX_PATTERN_LENGTH = 3

        // Rekey thresholds
        private const val REKEY_TIME_LIMIT = com.lifeline.app.util.AppConstants.Noise.REKEY_TIME_LIMIT_MS // 1 hour
        private const val REKEY_MESSAGE_LIMIT = com.lifeline.app.util.AppConstants.Noise.REKEY_MESSAGE_LIMIT_SESSION // 10k messages

        // Maximum payload size for safety
        private const val MAX_PAYLOAD_SIZE = com.lifeline.app.util.AppConstants.Noise.MAX_PAYLOAD_SIZE_BYTES

        // Constants for replay protection
        private const val NONCE_SIZE_BYTES = 4
        private const val REPLAY_WINDOW_SIZE = 1024
        private const val REPLAY_WINDOW_BYTES = REPLAY_WINDOW_SIZE / 8 // 128 bytes
        private const val HIGH_NONCE_WARNING_THRESHOLD = com.lifeline.app.util.AppConstants.Noise.HIGH_NONCE_WARNING_THRESHOLD

        private const val PQ_PROLOGUE_PREFIX = "LifeLine-PQ-v2:"

        // Sliding Window Replay Protection

        /**
         * Check if nonce is valid for replay protection.
         * highestReceivedNonce == -1L means no authenticated packet has been received yet.
         */
        private fun isValidNonce(receivedNonce: Long, highestReceivedNonce: Long, replayWindow: ByteArray): Boolean {
            if (receivedNonce < 0L || receivedNonce > UInt.MAX_VALUE.toLong()) {
                return false
            }
            if (highestReceivedNonce < 0L) {
                return true
            }
            if (receivedNonce + REPLAY_WINDOW_SIZE <= highestReceivedNonce) {
                return false  // Too old, outside window
            }
            if (receivedNonce > highestReceivedNonce) {
                return true  // Always accept newer nonces
            }

            val offset = (highestReceivedNonce - receivedNonce).toInt()
            val byteIndex = offset / 8
            val bitIndex = offset % 8

            return (replayWindow[byteIndex].toInt() and (1 shl bitIndex)) == 0  // Not yet seen
        }

        /**
         * Mark nonce as seen in replay window. Must only be called AFTER AEAD decryption succeeds.
         */
        private fun markNonceAsSeen(receivedNonce: Long, highestReceivedNonce: Long, replayWindow: ByteArray): Pair<Long, ByteArray> {
            val newReplayWindow = replayWindow.copyOf()

            if (highestReceivedNonce < 0L) {
                newReplayWindow.fill(0)
                newReplayWindow[0] = 1
                return Pair(receivedNonce, newReplayWindow)
            }

            var newHighestReceivedNonce = highestReceivedNonce

            if (receivedNonce > highestReceivedNonce) {
                val shiftLong = receivedNonce - highestReceivedNonce
                if (shiftLong >= REPLAY_WINDOW_SIZE) {
                    newReplayWindow.fill(0)
                } else {
                    val shift = shiftLong.toInt()
                    val byteShift = shift / 8
                    val bitShift = shift % 8
                    for (i in (REPLAY_WINDOW_BYTES - 1) downTo 0) {
                        val sourceByteIndex = i - byteShift
                        var newByte = 0

                        if (sourceByteIndex >= 0) {
                            newByte = (newReplayWindow[sourceByteIndex].toInt() and 0xFF) shl bitShift
                            if (sourceByteIndex > 0 && bitShift != 0) {
                                newByte = newByte or ((newReplayWindow[sourceByteIndex - 1].toInt() and 0xFF) ushr (8 - bitShift))
                            }
                        }

                        newReplayWindow[i] = (newByte and 0xFF).toByte()
                    }
                }

                newHighestReceivedNonce = receivedNonce
                newReplayWindow[0] = (newReplayWindow[0].toInt() or 1).toByte()
            } else {
                val offset = (highestReceivedNonce - receivedNonce).toInt()
                val byteIndex = offset / 8
                val bitIndex = offset % 8
                newReplayWindow[byteIndex] = (newReplayWindow[byteIndex].toInt() or (1 shl bitIndex)).toByte()
            }

            return Pair(newHighestReceivedNonce, newReplayWindow)
        }

        /**
         * Extract unsigned 4-byte big-endian nonce from combined payload <nonce><ciphertext>.
         */
        private fun extractNonceFromCiphertextPayload(combinedPayload: ByteArray): Pair<Long, ByteArray> {
            if (combinedPayload.size < NONCE_SIZE_BYTES) {
                Log.w(TAG, "Combined payload too small: ${combinedPayload.size} < $NONCE_SIZE_BYTES")
                throw IllegalArgumentException("Combined payload too small: ${combinedPayload.size} < $NONCE_SIZE_BYTES")
            }

            var extractedNonce = 0L
            for (i in 0 until NONCE_SIZE_BYTES) {
                extractedNonce = (extractedNonce shl 8) or (combinedPayload[i].toLong() and 0xFFL)
            }
            extractedNonce = extractedNonce and 0xFFFFFFFFL
            val ciphertext = combinedPayload.copyOfRange(NONCE_SIZE_BYTES, combinedPayload.size)
            return Pair(extractedNonce, ciphertext)
        }

        /**
         * Convert unsigned nonce to 4-byte array (big-endian).
         */
        private fun nonceToBytes(nonce: Long): ByteArray {
            val bytes = ByteArray(NONCE_SIZE_BYTES)
            var value = nonce
            for (i in (NONCE_SIZE_BYTES - 1) downTo 0) {
                bytes[i] = (value and 0xFFL).toByte()
                value = value ushr 8
            }
            return bytes
        }
    }

    // Noise Protocol objects
    private var handshakeState: HandshakeState? = null
    private var sendCipher: CipherState? = null
    private var receiveCipher: CipherState? = null

    // Session state
    private var state: NoiseSessionState = NoiseSessionState.Uninitialized
    private val creationTime = System.currentTimeMillis()
    private var handshakeStartMs: Long? = null
    private var lastHandshakeActivityMs: Long? = null
    private var handshakeMessage1: ByteArray? = null

    // Session counters
    private var currentPattern = 0
    private var messagesSent = 0L
    private var messagesReceived = 0L

    // Sliding window replay protection (-1L sentinel = no packet received yet)
    private var highestReceivedNonce = -1L
    private var replayWindow = ByteArray(REPLAY_WINDOW_BYTES)

    // Dedicated lock for CipherState nonce and AEAD operations
    private val cipherLock = Any()

    // Remote peer information
    private var remoteStaticPublicKey: ByteArray? = null
    private var handshakeHash: ByteArray? = null

    sealed class NoiseSessionState {
        object Uninitialized : NoiseSessionState()
        object Handshaking : NoiseSessionState()
        object Established : NoiseSessionState()
        data class Failed(val error: Throwable) : NoiseSessionState()

        override fun toString(): String = when (this) {
            is Uninitialized -> "uninitialized"
            is Handshaking -> "handshaking"
            is Established -> "established"
            is Failed -> "failed: ${error.message}"
        }
    }

    fun getState(): NoiseSessionState = state
    fun isEstablished(): Boolean = state is NoiseSessionState.Established
    fun isHandshaking(): Boolean = state is NoiseSessionState.Handshaking
    fun isPostQuantum(): Boolean = suite.isPostQuantum
    fun getCreationTime(): Long = creationTime
    fun isInitiatorRole(): Boolean = isInitiator
    fun getHandshakeStartMs(): Long? = handshakeStartMs
    fun getLastHandshakeActivityMs(): Long? = lastHandshakeActivityMs

    internal fun getHandshakeMessage1(): ByteArray? = handshakeMessage1?.clone()

    internal fun setLastHandshakeActivityForTest(timestampMs: Long) {
        lastHandshakeActivityMs = timestampMs
    }

    init {
        try {
            validateStaticKeys()
        } catch (e: Exception) {
            state = NoiseSessionState.Failed(e)
            Log.e(TAG, "Failed to initialize Noise session: ${e.message}")
        }
    }

    private fun validateStaticKeys() {
        if (localStaticPrivateKey.size != 32) {
            throw IllegalArgumentException("Local static private key must be 32 bytes, got ${localStaticPrivateKey.size}")
        }
        if (localStaticPublicKey.size != 32) {
            throw IllegalArgumentException("Local static public key must be 32 bytes, got ${localStaticPublicKey.size}")
        }
        if (localStaticPrivateKey.all { it == 0.toByte() }) {
            throw IllegalArgumentException("Local static private key cannot be all zeros")
        }
        if (localStaticPublicKey.all { it == 0.toByte() }) {
            throw IllegalArgumentException("Local static public key cannot be all zeros")
        }
    }

    private fun initializeNoiseHandshake(role: Int) {
        try {
            val hs = HandshakeState(suite.protocolName, role)

            // Bind PQ suite ID cryptographically into the Noise transcript prologue.
            if (suite.isPostQuantum) {
                val prologue = "$PQ_PROLOGUE_PREFIX${suite.suiteId}".toByteArray(Charsets.UTF_8)
                hs.setPrologue(prologue, 0, prologue.size)
            }

            if (hs.needsLocalKeyPair()) {
                val localKeyPair = hs.getLocalKeyPair()
                    ?: throw IllegalStateException("HandshakeState returned null for local key pair")
                localKeyPair.setPrivateKey(localStaticPrivateKey, 0)
                if (!localKeyPair.hasPrivateKey() || !localKeyPair.hasPublicKey()) {
                    throw IllegalStateException("Failed to set static identity keys")
                }
            }
            hs.start()
            handshakeState = hs
        } catch (e: Exception) {
            Log.e(TAG, "Handshake init failed for $peerID (${suite.protocolName}): ${e.message}", e)
            throw e
        }
    }

    /**
     * Start handshake as INITIATOR.
     * Returns framed Msg 1 (1,216B + 4B header for PQ_XXHFS_MLKEM768, or 32B raw for CLASSIC_XX).
     */
    @Synchronized
    fun startHandshake(): ByteArray {
        if (!isInitiator) {
            throw IllegalStateException("Only initiator can start handshake")
        }
        if (state != NoiseSessionState.Uninitialized) {
            throw IllegalStateException("Handshake already started")
        }

        try {
            initializeNoiseHandshake(HandshakeState.INITIATOR)
            state = NoiseSessionState.Handshaking
            val now = System.currentTimeMillis()
            if (handshakeStartMs == null) {
                handshakeStartMs = now
            }
            lastHandshakeActivityMs = now

            val messageBuffer = ByteArray(suite.message1Size + MAX_PAYLOAD_SIZE)
            val handshakeStateLocal = handshakeState ?: throw IllegalStateException("Handshake state is null")
            val messageLength = handshakeStateLocal.writeMessage(messageBuffer, 0, null, 0, 0)
            currentPattern++
            val rawFirstMessage = messageBuffer.copyOf(messageLength)
            messageBuffer.fill(0)

            if (rawFirstMessage.size != suite.message1Size) {
                Log.w(TAG, "${suite.name} msg 1 size ${rawFirstMessage.size} != expected ${suite.message1Size}")
            }

            val wireFirstMessage = NoiseHandshakeFrame.encode(suite, step = 1, rawNoiseMessage = rawFirstMessage)
            handshakeMessage1 = wireFirstMessage.clone()
            return wireFirstMessage
        } catch (e: Exception) {
            state = NoiseSessionState.Failed(e)
            Log.e(TAG, "Failed to start handshake with $peerID: ${e.message}")
            throw e
        }
    }

    /**
     * Process incoming handshake message (either framed PQ or raw legacy v1).
     */
    @Synchronized
    fun processHandshakeMessage(wireMessage: ByteArray): ByteArray? {
        try {
            val decoded = NoiseHandshakeFrame.decode(wireMessage)
            if (decoded.suite != suite) {
                throw IllegalArgumentException(
                    "Handshake suite mismatch for $peerID: expected ${suite.name}, got ${decoded.suite.name}"
                )
            }
            val expectedIncomingStep = currentPattern + 1
            if (suite.isPostQuantum && decoded.step != expectedIncomingStep) {
                throw IllegalArgumentException(
                    "Unexpected PQ handshake step for $peerID: expected $expectedIncomingStep, got ${decoded.step}"
                )
            }

            if (state == NoiseSessionState.Uninitialized && !isInitiator) {
                initializeNoiseHandshake(HandshakeState.RESPONDER)
                state = NoiseSessionState.Handshaking
                if (handshakeStartMs == null) {
                    handshakeStartMs = System.currentTimeMillis()
                }
            }

            if (state != NoiseSessionState.Handshaking) {
                throw IllegalStateException("Invalid state for handshake: $state")
            }
            lastHandshakeActivityMs = System.currentTimeMillis()

            val handshakeStateLocal = handshakeState ?: throw IllegalStateException("Handshake state is null")
            val rawMessage = decoded.payload
            val bufferSize = suite.maxHandshakeMessageSize + MAX_PAYLOAD_SIZE
            val payloadBuffer = ByteArray(bufferSize)

            try {
                handshakeStateLocal.readMessage(rawMessage, 0, rawMessage.size, payloadBuffer, 0)
            } finally {
                payloadBuffer.fill(0)
            }
            currentPattern++

            return when (handshakeStateLocal.getAction()) {
                HandshakeState.WRITE_MESSAGE -> {
                    val responseBuffer = ByteArray(bufferSize)
                    val responseLength = handshakeStateLocal.writeMessage(responseBuffer, 0, null, 0, 0)
                    currentPattern++
                    val rawResponse = responseBuffer.copyOf(responseLength)
                    responseBuffer.fill(0)

                    val wireResponse = NoiseHandshakeFrame.encode(
                        suite = suite,
                        step = currentPattern,
                        rawNoiseMessage = rawResponse
                    )
                    completeHandshake()
                    wireResponse
                }

                HandshakeState.SPLIT -> {
                    completeHandshake()
                    null
                }

                HandshakeState.FAILED -> {
                    throw Exception("Handshake failed - Noise library reported FAILED state")
                }

                else -> null
            }
        } catch (e: Exception) {
            state = NoiseSessionState.Failed(e)
            Log.e(TAG, "Handshake failed with $peerID: ${e.message}", e)
            throw e
        }
    }

    @Synchronized
    private fun completeHandshake() {
        if (currentPattern < NOISE_XX_PATTERN_LENGTH) {
            return
        }

        try {
            val activeHandshake = handshakeState ?: throw NoiseSessionError.HandshakeFailed

            if (!activeHandshake.hasRemotePublicKey()) throw NoiseSessionError.HandshakeFailed
            val remoteDH = activeHandshake.getRemotePublicKey()
                ?: throw NoiseSessionError.HandshakeFailed
            val authenticatedRemoteKey = ByteArray(NoisePeerIdentity.STATIC_PUBLIC_KEY_SIZE)
            remoteDH.getPublicKey(authenticatedRemoteKey, 0)
            val derivedPeerID = NoisePeerIdentity.derivePeerID(authenticatedRemoteKey)
            if (!NoisePeerIdentity.matchesClaimedPeerID(peerID, authenticatedRemoteKey)) {
                authenticatedRemoteKey.fill(0)
                throw NoiseSessionError.PeerIdentityMismatch(peerID, derivedPeerID)
            }
            remoteStaticPublicKey = authenticatedRemoteKey

            val cipherPair = activeHandshake.split()
            sendCipher = cipherPair.getSender()
            receiveCipher = cipherPair.getReceiver()

            handshakeHash = activeHandshake.getHandshakeHash().clone()

            activeHandshake.destroy()
            handshakeState = null

            messagesSent = 0L
            messagesReceived = 0L
            currentPattern = 0

            highestReceivedNonce = -1L
            replayWindow = ByteArray(REPLAY_WINDOW_BYTES)

            state = NoiseSessionState.Established
            Log.i(
                TAG,
                "Handshake established with $peerID (${if (isInitiator) "initiator" else "responder"}, suite=${suite.name})"
            )
        } catch (e: Exception) {
            state = NoiseSessionState.Failed(e)
            Log.e(TAG, "Failed to complete handshake: ${e.message}")
            throw e
        }
    }

    // Transport Encryption

    /**
     * Encrypt data in transport mode using ChaCha20-Poly1305 with 4-byte nonce synchronization.
     */
    fun encrypt(data: ByteArray): ByteArray {
        if (!isEstablished()) {
            throw IllegalStateException("Session not established")
        }

        synchronized(cipherLock) {
            if (!isEstablished()) {
                throw IllegalStateException("Session not established during cipher operation")
            }
            val cipher = sendCipher ?: throw IllegalStateException("Send cipher not available")

            if (messagesSent >= UInt.MAX_VALUE.toLong()) {
                throw SessionError.NonceExceeded("Nonce value $messagesSent exceeds 4-byte limit")
            }

            try {
                if (cipher.macLength != 16) {
                    throw IllegalStateException("Send cipher MAC length is not 16")
                }

                val currentNonce = messagesSent
                val ciphertext = ByteArray(data.size + cipher.macLength)
                cipher.setNonce(currentNonce)
                val ciphertextLength = cipher.encryptWithAd(null, data, 0, ciphertext, 0, data.size)

                messagesSent++

                val nonceBytes = nonceToBytes(currentNonce)
                val combinedPayload = ByteArray(NONCE_SIZE_BYTES + ciphertextLength)
                System.arraycopy(nonceBytes, 0, combinedPayload, 0, NONCE_SIZE_BYTES)
                System.arraycopy(ciphertext, 0, combinedPayload, NONCE_SIZE_BYTES, ciphertextLength)

                if (currentNonce > HIGH_NONCE_WARNING_THRESHOLD) {
                    Log.w(TAG, "High send nonce $currentNonce for $peerID - rekey recommended")
                }

                return combinedPayload
            } catch (e: SessionError) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Encryption failed for $peerID: ${e.message}")
                throw SessionError.EncryptionFailed
            }
        }
    }

    /**
     * Decrypt data in transport mode using ChaCha20-Poly1305 with sliding window replay protection.
     */
    fun decrypt(combinedPayload: ByteArray): ByteArray {
        if (!isEstablished()) {
            throw IllegalStateException("Session not established")
        }

        synchronized(cipherLock) {
            if (!isEstablished()) {
                throw IllegalStateException("Session not established during cipher operation")
            }
            val cipher = receiveCipher ?: throw IllegalStateException("Receive cipher not available")

            try {
                val (extractedNonce, ciphertext) = extractNonceFromCiphertextPayload(combinedPayload)

                if (ciphertext.size < cipher.macLength) {
                    Log.w(TAG, "Ciphertext too short: ${ciphertext.size} < ${cipher.macLength}")
                    throw SessionError.DecryptionFailed
                }

                if (!isValidNonce(extractedNonce, highestReceivedNonce, replayWindow)) {
                    Log.w(TAG, "Replay attack detected: nonce $extractedNonce rejected for $peerID")
                    throw SessionError.DecryptionFailed
                }

                val plaintext = ByteArray(ciphertext.size)
                cipher.setNonce(extractedNonce)
                val plaintextLength = cipher.decryptWithAd(null, ciphertext, 0, plaintext, 0, ciphertext.size)

                // Mutate replay window and counter ONLY after AEAD authentication succeeds.
                val (newHighestReceivedNonce, newReplayWindow) = markNonceAsSeen(
                    extractedNonce,
                    highestReceivedNonce,
                    replayWindow
                )
                highestReceivedNonce = newHighestReceivedNonce
                replayWindow = newReplayWindow
                messagesReceived++

                if (extractedNonce > HIGH_NONCE_WARNING_THRESHOLD) {
                    Log.w(TAG, "High receive nonce $extractedNonce for $peerID - rekey recommended")
                }

                return plaintext.copyOf(plaintextLength)
            } catch (e: SessionError) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Decrypt failed for $peerID: ${e.message} (state=$state, highestNonce=$highestReceivedNonce)")
                throw SessionError.DecryptionFailed
            }
        }
    }

    fun getRemoteStaticPublicKey(): ByteArray? = remoteStaticPublicKey?.clone()

    fun getHandshakeHash(): ByteArray? = handshakeHash?.clone()

    fun needsRekey(): Boolean {
        if (!isEstablished()) return false
        val timeLimit = System.currentTimeMillis() - creationTime > REKEY_TIME_LIMIT
        val messageLimit = (messagesSent + messagesReceived) > REKEY_MESSAGE_LIMIT
        return timeLimit || messageLimit
    }

    fun getSessionStats(): String = buildString {
        appendLine("NoiseSession with $peerID:")
        appendLine("  Suite: ${suite.protocolName} (PQ=${suite.isPostQuantum})")
        appendLine("  State: $state")
        appendLine("  Role: ${if (isInitiator) "initiator" else "responder"}")
        appendLine("  Messages sent: $messagesSent")
        appendLine("  Messages received: $messagesReceived")
        appendLine("  Session age: ${(System.currentTimeMillis() - creationTime) / 1000}s")
        appendLine("  Needs rekey: ${needsRekey()}")
        appendLine("  Has remote key: ${remoteStaticPublicKey != null}")
        appendLine("  Has send cipher: ${sendCipher != null}")
        appendLine("  Has receive cipher: ${receiveCipher != null}")
    }

    @Synchronized
    fun reset() {
        try {
            destroy()
            state = NoiseSessionState.Uninitialized
            messagesSent = 0L
            messagesReceived = 0L
            currentPattern = 0
            highestReceivedNonce = -1L
            replayWindow = ByteArray(REPLAY_WINDOW_BYTES)
            remoteStaticPublicKey = null
            handshakeHash = null
        } catch (e: Exception) {
            state = NoiseSessionState.Failed(e)
            Log.e(TAG, "Failed to reset session: ${e.message}")
        }
    }

    @Synchronized
    fun destroy() {
        try {
            sendCipher?.destroy()
            receiveCipher?.destroy()
            handshakeState?.destroy()

            remoteStaticPublicKey?.fill(0)
            handshakeHash?.fill(0)
            handshakeMessage1?.fill(0)

            sendCipher = null
            receiveCipher = null
            handshakeState = null
            remoteStaticPublicKey = null
            handshakeHash = null
            handshakeMessage1 = null

            if (state !is NoiseSessionState.Failed) {
                state = NoiseSessionState.Failed(Exception("Session destroyed"))
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error during session cleanup: ${e.message}")
        }
    }
}

sealed class SessionError(message: String, cause: Throwable? = null) : Exception(message, cause) {
    object InvalidState : SessionError("Session in invalid state")
    object NotEstablished : SessionError("Session not established")
    object HandshakeFailed : SessionError("Handshake failed")
    object EncryptionFailed : SessionError("Encryption failed")
    object DecryptionFailed : SessionError("Decryption failed")
    class HandshakeInitializationFailed(message: String) : SessionError("Handshake initialization failed: $message")
    class NonceExceeded(message: String) : SessionError(message)
}
