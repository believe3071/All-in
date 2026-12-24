package com.gaeul.allin;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Trae CN request-body encryption (llm_utils_chat): AES-256-GCM with the desktop client's
 * built-in BASE_KEY, a per-request 8-byte salt sent as {@code x-request-pin} (16 hex chars),
 * a random 12-byte nonce, and the unix seconds sent as {@code x-requested-at} used as AAD.
 * The wire body is base64(nonce || ciphertext || tag). The official client sends this shape;
 * plaintext bodies on the helper endpoint are what upstream appears to flag with 4011.
 */
final class TraeBodyCrypto {
    // resources/app/extensions/ai-completion/resource/aiserver/server.js in the CN desktop client.
    static final String BASE_KEY_HEX = "6195f24ca4d430f8a4833de7db8dac37d148a084e7464a351ffa68585c16b955";
    static final int KEY_LEN = 32, SALT_LEN = 8, NONCE_LEN = 12, TAG_LEN = 16;
    private static final SecureRandom RNG = new SecureRandom();

    private TraeBodyCrypto() {}

    static final class Encrypted {
        final String bodyBase64, requestPin, requestedAt;
        Encrypted(String bodyBase64, String requestPin, String requestedAt) {
            this.bodyBase64 = bodyBase64; this.requestPin = requestPin; this.requestedAt = requestedAt;
        }
    }

    static byte[] deriveKey(byte[] base, byte[] salt) {
        if (base == null || base.length != KEY_LEN) throw new IllegalArgumentException("base key must be 32 bytes");
        if (salt == null || salt.length != SALT_LEN) throw new IllegalArgumentException("salt must be 8 bytes");
        byte[] k = base.clone();
        for (int i = 0; i < SALT_LEN; i++) k[i] ^= salt[i];
        return k;
    }

    static Encrypted encrypt(String plaintext, long atSeconds) throws Exception {
        byte[] base = unhex(BASE_KEY_HEX);
        byte[] salt = new byte[SALT_LEN]; RNG.nextBytes(salt);
        byte[] nonce = new byte[NONCE_LEN]; RNG.nextBytes(nonce);
        String requestedAt = Long.toString(atSeconds);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(deriveKey(base, salt), "AES"), new GCMParameterSpec(TAG_LEN * 8, nonce));
        c.updateAAD(requestedAt.getBytes(StandardCharsets.UTF_8));
        byte[] sealed = c.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
        byte[] out = new byte[NONCE_LEN + sealed.length];
        System.arraycopy(nonce, 0, out, 0, NONCE_LEN);
        System.arraycopy(sealed, 0, out, NONCE_LEN, sealed.length);
        return new Encrypted(TraeDevice.b64(out), TraeDevice.hex(salt), requestedAt);
    }

    /** Inverse of {@link #encrypt}; used by tests and by a future encrypted-response path. */
    static String decrypt(String bodyBase64, String requestPin, String requestedAt) throws Exception {
        byte[] base = unhex(BASE_KEY_HEX);
        byte[] blob = TraeDevice.unb64(bodyBase64);
        if (blob.length < NONCE_LEN + TAG_LEN) throw new IllegalArgumentException("encrypted blob too short");
        byte[] salt = unhex(requestPin);
        byte[] nonce = new byte[NONCE_LEN];
        System.arraycopy(blob, 0, nonce, 0, NONCE_LEN);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(deriveKey(base, salt), "AES"), new GCMParameterSpec(TAG_LEN * 8, nonce));
        c.updateAAD(requestedAt.getBytes(StandardCharsets.UTF_8));
        byte[] plain = c.doFinal(blob, NONCE_LEN, blob.length - NONCE_LEN);
        return new String(plain, StandardCharsets.UTF_8);
    }

    private static byte[] unhex(String s) {
        if (s == null || (s.length() & 1) != 0) throw new IllegalArgumentException("invalid hex");
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        return out;
    }
}
