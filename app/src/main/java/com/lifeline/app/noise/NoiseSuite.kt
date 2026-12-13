package com.lifeline.app.noise

/**
 * Cryptographic suites supported by LifeLine's Noise transport layer.
 *
 * PQ_XXHFS_MLKEM768 is the default baseline suite: Hybrid Post-Quantum Noise
 * combining classical X25519 ECDH with NIST FIPS 203 ML-KEM-768 via Noise HFS.
 * CLASSIC_XX is retained strictly for backward compatibility with legacy v1 peers
 * that have not been pinned as post-quantum capable.
 */
enum class NoiseSuite(
    val suiteId: Byte,
    val protocolName: String,
    val isPostQuantum: Boolean,
    val message1Size: Int,
    val message2Size: Int,
    val message3Size: Int
) {
    CLASSIC_XX(
        suiteId = 0x01,
        protocolName = "Noise_XX_25519_ChaChaPoly_SHA256",
        isPostQuantum = false,
        message1Size = 32,   // -> e (32)
        message2Size = 96,   // <- e (32), ee, s (32+16), es, payload (0+16)
        message3Size = 64    // -> s (32+16), se, payload (0+16)
    ),
    PQ_XXHFS_MLKEM768(
        suiteId = 0x02,
        protocolName = "Noise_XXhfs_25519+MLKEM768_ChaChaPoly_SHA256",
        isPostQuantum = true,
        message1Size = 1216, // -> e (32), f (1184 ML-KEM-768 ek)
        message2Size = 1184, // <- e (32), f (1088 ML-KEM-768 ct), ee, ff, s (32+16), es, payload (0+16)
        message3Size = 64    // -> s (32+16), se, payload (0+16)
    );

    val maxHandshakeMessageSize: Int
        get() = maxOf(message1Size, message2Size, message3Size)

    companion object {
        val DEFAULT: NoiseSuite = PQ_XXHFS_MLKEM768

        fun fromSuiteId(id: Byte): NoiseSuite? = entries.firstOrNull { it.suiteId == id }
    }
}

/**
 * Explicit wire envelope for Post-Quantum Noise handshake frames.
 *
 * Format: [0x50 ('P'), 0x51 ('Q'), suiteId (1B), step (1B in 1..3), rawNoiseMessage...]
 *
 * Legacy v1 classical Noise_XX frames are sent unframed (32B / 96B / 64B) for wire compatibility.
 * Explicit framing eliminates fragile message-length heuristics for collision detection,
 * responder restarts, and suite negotiation.
 */
object NoiseHandshakeFrame {
    private const val MAGIC_0: Byte = 0x50 // 'P'
    private const val MAGIC_1: Byte = 0x51 // 'Q'
    const val HEADER_SIZE: Int = 4

    data class DecodedFrame(
        val suite: NoiseSuite,
        val step: Int,
        val payload: ByteArray
    )

    fun encode(suite: NoiseSuite, step: Int, rawNoiseMessage: ByteArray): ByteArray {
        require(step in 1..3) { "Invalid Noise handshake step: $step" }
        if (!suite.isPostQuantum) {
            return rawNoiseMessage
        }
        val framed = ByteArray(HEADER_SIZE + rawNoiseMessage.size)
        framed[0] = MAGIC_0
        framed[1] = MAGIC_1
        framed[2] = suite.suiteId
        framed[3] = step.toByte()
        System.arraycopy(rawNoiseMessage, 0, framed, HEADER_SIZE, rawNoiseMessage.size)
        return framed
    }

    fun isPqFrame(wireMessage: ByteArray): Boolean {
        return wireMessage.size > HEADER_SIZE &&
            wireMessage[0] == MAGIC_0 &&
            wireMessage[1] == MAGIC_1 &&
            NoiseSuite.fromSuiteId(wireMessage[2])?.isPostQuantum == true &&
            wireMessage[3].toInt() in 1..3
    }

    fun decode(wireMessage: ByteArray): DecodedFrame {
        if (isPqFrame(wireMessage)) {
            val suite = NoiseSuite.fromSuiteId(wireMessage[2])
                ?: throw IllegalArgumentException("Unsupported PQ Noise suite: ${wireMessage[2]}")
            val step = wireMessage[3].toInt()
            val payload = wireMessage.copyOfRange(HEADER_SIZE, wireMessage.size)
            return DecodedFrame(suite, step, payload)
        }
        val inferredStep = when (wireMessage.size) {
            NoiseSuite.CLASSIC_XX.message1Size -> 1
            NoiseSuite.CLASSIC_XX.message2Size -> 2
            NoiseSuite.CLASSIC_XX.message3Size -> 3
            else -> 0
        }
        return DecodedFrame(NoiseSuite.CLASSIC_XX, inferredStep, wireMessage)
    }

    fun isMessage1(wireMessage: ByteArray): Boolean {
        if (isPqFrame(wireMessage)) {
            return wireMessage[3].toInt() == 1
        }
        return wireMessage.size == NoiseSuite.CLASSIC_XX.message1Size
    }
}
