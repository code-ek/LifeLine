package com.lifeline.app.noise.southernstorm.protocol;

import org.bouncycastle.crypto.AsymmetricCipherKeyPair;
import org.bouncycastle.crypto.SecretWithEncapsulation;
import org.bouncycastle.crypto.generators.MLKEMKeyPairGenerator;
import org.bouncycastle.crypto.kems.MLKEMExtractor;
import org.bouncycastle.crypto.kems.MLKEMGenerator;
import org.bouncycastle.crypto.params.MLKEMKeyGenerationParameters;
import org.bouncycastle.crypto.params.MLKEMParameters;
import org.bouncycastle.crypto.params.MLKEMPrivateKeyParameters;
import org.bouncycastle.crypto.params.MLKEMPublicKeyParameters;

import java.security.SecureRandom;
import java.util.Arrays;

/**
 * NIST FIPS 203 ML-KEM-768 hybrid key encapsulation state for Noise HFS patterns
 * (Noise_XXhfs_25519+MLKEM768_ChaChaPoly_SHA256).
 *
 * Uses BouncyCastle 1.85's non-deprecated core FIPS 203 ML-KEM-768 implementation:
 * - Initiator (Alice) encapsulation key (ek): 1,184 bytes
 * - Responder (Bob) ciphertext (ct): 1,088 bytes
 * - Shared secret (ss): 32 bytes
 */
final class MLKEM768DHState implements DHStateHybrid {

    static final int ENCAPSULATION_KEY_BYTES = 1184;
    static final int CIPHERTEXT_BYTES = 1088;
    static final int SHARED_SECRET_BYTES = 32;

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    enum KeyType {
        None,
        AlicePrivate,
        AlicePublic,
        BobCalculated,
        BobPublic
    }

    private KeyType keyType = KeyType.None;
    private byte[] publicBytes = null;          // ek (1184B) for Alice, ct (1088B) for Bob
    private byte[] decapsulationKeyBytes = null; // dk (2400B) for Alice
    private byte[] sharedSecretBytes = null;    // ss (32B) precomputed by Bob during encapsulate

    private boolean isAlice() {
        return keyType == KeyType.AlicePrivate || keyType == KeyType.AlicePublic;
    }

    @Override
    public void destroy() {
        clearKey();
    }

    @Override
    public String getDHName() {
        return "MLKEM768";
    }

    @Override
    public int getPublicKeyLength() {
        return isAlice() ? ENCAPSULATION_KEY_BYTES : CIPHERTEXT_BYTES;
    }

    @Override
    public int getPrivateKeyLength() {
        return decapsulationKeyBytes != null ? decapsulationKeyBytes.length : 0;
    }

    @Override
    public int getSharedKeyLength() {
        return SHARED_SECRET_BYTES;
    }

    @Override
    public void generateKeyPair() {
        clearKey();
        MLKEMKeyPairGenerator keyGen = new MLKEMKeyPairGenerator();
        keyGen.init(new MLKEMKeyGenerationParameters(SECURE_RANDOM, MLKEMParameters.ml_kem_768));
        AsymmetricCipherKeyPair kp = keyGen.generateKeyPair();

        MLKEMPublicKeyParameters pub = (MLKEMPublicKeyParameters) kp.getPublic();
        MLKEMPrivateKeyParameters priv = (MLKEMPrivateKeyParameters) kp.getPrivate();

        byte[] encodedPub = pub.getEncoded();
        byte[] encodedPriv = priv.getEncoded();
        if (encodedPub.length != ENCAPSULATION_KEY_BYTES) {
            Noise.destroy(encodedPub);
            Noise.destroy(encodedPriv);
            throw new IllegalStateException("Unexpected ML-KEM-768 public key length: " + encodedPub.length);
        }

        this.publicBytes = encodedPub;
        this.decapsulationKeyBytes = encodedPriv;
        this.keyType = KeyType.AlicePrivate;
    }

    @Override
    public void generateKeyPair(DHState remote) {
        if (remote == null) {
            generateKeyPair();
            return;
        }
        if (!(remote instanceof MLKEM768DHState)) {
            throw new IllegalStateException("Mismatched hybrid KEM objects");
        }
        MLKEM768DHState r = (MLKEM768DHState) remote;
        if (r.isAlice() && r.publicBytes != null) {
            if (r.publicBytes.length != ENCAPSULATION_KEY_BYTES) {
                throw new IllegalArgumentException("Invalid ML-KEM-768 encapsulation key length: " + r.publicBytes.length);
            }
            clearKey();
            MLKEMPublicKeyParameters remotePub = new MLKEMPublicKeyParameters(
                MLKEMParameters.ml_kem_768,
                r.publicBytes
            );
            MLKEMGenerator generator = new MLKEMGenerator(SECURE_RANDOM);
            SecretWithEncapsulation result = generator.generateEncapsulated(remotePub);
            try {
                byte[] ct = result.getEncapsulation().clone();
                byte[] ss = result.getSecret().clone();
                if (ct.length != CIPHERTEXT_BYTES || ss.length != SHARED_SECRET_BYTES) {
                    Noise.destroy(ct);
                    Noise.destroy(ss);
                    throw new IllegalStateException(
                        "Unexpected ML-KEM-768 encapsulation output: ct=" + ct.length + ", ss=" + ss.length
                    );
                }
                this.publicBytes = ct;
                this.sharedSecretBytes = ss;
                this.keyType = KeyType.BobCalculated;
            } finally {
                try {
                    result.destroy();
                } catch (Exception ignored) {
                    // Best-effort destruction of BouncyCastle SecretWithEncapsulation
                }
            }
        } else {
            generateKeyPair();
        }
    }

    @Override
    public void getPublicKey(byte[] key, int offset) {
        int len = getPublicKeyLength();
        if (publicBytes != null && publicBytes.length == len) {
            System.arraycopy(publicBytes, 0, key, offset, len);
        } else {
            Arrays.fill(key, offset, offset + len, (byte) 0);
        }
    }

    @Override
    public void setPublicKey(byte[] key, int offset) {
        int expectedLen = getPublicKeyLength();
        if (publicBytes != null) {
            Noise.destroy(publicBytes);
        }
        publicBytes = new byte[expectedLen];
        System.arraycopy(key, offset, publicBytes, 0, expectedLen);
    }

    @Override
    public void getPrivateKey(byte[] key, int offset) {
        if (decapsulationKeyBytes != null) {
            System.arraycopy(decapsulationKeyBytes, 0, key, offset, decapsulationKeyBytes.length);
        }
    }

    @Override
    public void setPrivateKey(byte[] key, int offset) {
        throw new UnsupportedOperationException("Static or fixed ML-KEM-768 private keys are not supported");
    }

    @Override
    public void setToNullPublicKey() {
        clearKey();
    }

    @Override
    public void clearKey() {
        if (publicBytes != null) {
            Noise.destroy(publicBytes);
            publicBytes = null;
        }
        if (decapsulationKeyBytes != null) {
            Noise.destroy(decapsulationKeyBytes);
            decapsulationKeyBytes = null;
        }
        if (sharedSecretBytes != null) {
            Noise.destroy(sharedSecretBytes);
            sharedSecretBytes = null;
        }
        keyType = KeyType.None;
    }

    @Override
    public boolean hasPublicKey() {
        return publicBytes != null;
    }

    @Override
    public boolean hasPrivateKey() {
        return decapsulationKeyBytes != null || sharedSecretBytes != null;
    }

    @Override
    public boolean isNullPublicKey() {
        return false;
    }

    @Override
    public void calculate(byte[] sharedKey, int offset, DHState publicDH) {
        if (!(publicDH instanceof MLKEM768DHState)) {
            throw new IllegalArgumentException("Incompatible hybrid KEM algorithm");
        }
        MLKEM768DHState other = (MLKEM768DHState) publicDH;
        if (keyType == KeyType.AlicePrivate) {
            if (decapsulationKeyBytes == null || other.publicBytes == null || other.publicBytes.length != CIPHERTEXT_BYTES) {
                throw new IllegalStateException("Invalid ML-KEM-768 decapsulation inputs");
            }
            MLKEMPrivateKeyParameters privParams = new MLKEMPrivateKeyParameters(
                MLKEMParameters.ml_kem_768,
                decapsulationKeyBytes
            );
            MLKEMExtractor extractor = new MLKEMExtractor(privParams);
            byte[] ss = extractor.extractSecret(other.publicBytes);
            try {
                if (ss.length != SHARED_SECRET_BYTES) {
                    throw new IllegalStateException("Unexpected ML-KEM-768 shared secret length: " + ss.length);
                }
                System.arraycopy(ss, 0, sharedKey, offset, SHARED_SECRET_BYTES);
            } finally {
                Noise.destroy(ss);
                // Ephemeral decapsulation key is single-use: zeroize and invalidate state immediately.
                Noise.destroy(decapsulationKeyBytes);
                decapsulationKeyBytes = null;
                keyType = KeyType.None;
            }
        } else if (keyType == KeyType.BobCalculated) {
            if (sharedSecretBytes == null || sharedSecretBytes.length != SHARED_SECRET_BYTES) {
                throw new IllegalStateException("ML-KEM-768 responder shared secret missing");
            }
            try {
                System.arraycopy(sharedSecretBytes, 0, sharedKey, offset, SHARED_SECRET_BYTES);
            } finally {
                // Single-use shared secret: zeroize and invalidate state immediately.
                Noise.destroy(sharedSecretBytes);
                sharedSecretBytes = null;
                keyType = KeyType.None;
            }
        } else {
            throw new IllegalStateException("Cannot calculate ML-KEM-768 shared secret in state: " + keyType);
        }
    }

    @Override
    public void copyFrom(DHState other) {
        if (!(other instanceof MLKEM768DHState)) {
            throw new IllegalStateException("Mismatched ML-KEM-768 objects");
        }
        if (other == this) {
            return;
        }
        MLKEM768DHState src = (MLKEM768DHState) other;
        clearKey();
        if (src.keyType == KeyType.AlicePublic || src.keyType == KeyType.BobPublic) {
            this.keyType = src.keyType;
            this.publicBytes = src.publicBytes != null ? src.publicBytes.clone() : null;
        } else if (src.keyType != KeyType.None) {
            throw new IllegalStateException("Cannot copy ephemeral ML-KEM-768 secret state");
        }
    }

    @Override
    public void copyFrom(DHState other, DHState remote) {
        copyFrom(other);
    }

    @Override
    public void specifyPeer(DHState local) {
        if (!(local instanceof MLKEM768DHState)) {
            return;
        }
        clearKey();
        if (((MLKEM768DHState) local).keyType == KeyType.AlicePrivate) {
            keyType = KeyType.BobPublic;
        } else {
            keyType = KeyType.AlicePublic;
        }
    }
}
