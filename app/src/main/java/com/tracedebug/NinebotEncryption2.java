package com.tracedebug;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;

final class NinebotEncryption2 {
    private static final byte[] APK_CONSTANT = hex(
            "97CFB802844143DE56002B3B34780A5D"
    );

    private final byte[] first16 = new byte[16];
    private final byte[] fallbackPassword;
    private byte[] initialMask;
    private SecretKeySpec sessionKey;
    private byte[] authParameter;

    NinebotEncryption2(String bluetoothName) throws Exception {
        byte[] ascii = ascii(bluetoothName);
        System.arraycopy(ascii, 0, first16, 0, Math.min(16, ascii.length));
        fallbackPassword = ascii.length > 16
                ? Arrays.copyOfRange(ascii, ascii.length - 16, ascii.length)
                : first16.clone();
        initialMask = aesBlock(keyFromDigest(sha1(concat(first16, APK_CONSTANT))), APK_CONSTANT);
    }

    void establish(byte[] password16, byte[] auth16) throws Exception {
        requireLength(password16, 16, "password");
        requireLength(auth16, 16, "auth");
        sessionKey = keyFromDigest(sha1(concat(password16, auth16)));
        authParameter = auth16.clone();
    }

    void establishPairing(byte[] auth16) throws Exception {
        establish(fallbackPassword, auth16);
    }

    byte[] encryptInitial(byte[] plainFrame) throws Exception {
        requireFrame(plainFrame);
        if (initialMask == null) {
            throw new IllegalStateException("Encryption2 is not initialized");
        }
        byte[] encryptedBody = new byte[plainFrame.length - 3];
        int sum = 0;
        for (int index = 3; index < plainFrame.length; index++) {
            int value = plainFrame[index] & 0xFF;
            encryptedBody[index - 3] = (byte) (value ^ initialMask[(index - 3) & 15]);
            sum = (sum + value) & 0xFFFF;
        }
        int complemented = (~sum) & 0xFFFF;
        return concat(
                Arrays.copyOfRange(plainFrame, 0, 3),
                encryptedBody,
                new byte[]{
                        0,
                        0,
                        (byte) complemented,
                        (byte) (complemented >>> 8),
                        0,
                        0
                }
        );
    }

    byte[] decryptInitial(byte[] encryptedFrame) throws Exception {
        if (encryptedFrame.length < 9) {
            throw new IllegalArgumentException("Encryption2 initial frame is too short");
        }
        byte[] plain = Arrays.copyOf(encryptedFrame, encryptedFrame.length - 6);
        for (int index = 3; index < plain.length; index++) {
            plain[index] ^= initialMask[(index - 3) & 15];
        }
        return plain;
    }

    byte[] encryptFrame(int counter, byte[] plainFrame) throws Exception {
        requireSession();
        requireFrame(plainFrame);
        if (counter < 1 || counter > 0xFFFF) {
            throw new IllegalArgumentException("Encryption2 counter out of range");
        }
        byte[] encryptedBody = counterXor(
                counter,
                Arrays.copyOfRange(plainFrame, 3, plainFrame.length)
        );
        byte[] mac = mac(counter, plainFrame);
        return concat(
                Arrays.copyOfRange(plainFrame, 0, 3),
                encryptedBody,
                mac,
                new byte[]{(byte) (counter >>> 8), (byte) counter}
        );
    }

    DecryptedFrame decryptFrame(byte[] encryptedFrame) throws Exception {
        requireSession();
        if (encryptedFrame.length < 9) {
            throw new IllegalArgumentException("Encryption2 frame is too short");
        }
        int counter = ((encryptedFrame[encryptedFrame.length - 2] & 0xFF) << 8)
                | (encryptedFrame[encryptedFrame.length - 1] & 0xFF);
        byte[] body = counterXor(
                counter,
                Arrays.copyOfRange(encryptedFrame, 3, encryptedFrame.length - 6)
        );
        byte[] plain = concat(Arrays.copyOfRange(encryptedFrame, 0, 3), body);
        byte[] expectedMac = mac(counter, plain);
        boolean valid = true;
        for (int index = 0; index < 4; index++) {
            valid &= expectedMac[index] == encryptedFrame[encryptedFrame.length - 6 + index];
        }
        return new DecryptedFrame(counter, valid, plain);
    }

    private byte[] counterXor(int counter, byte[] body) throws Exception {
        byte[] nonce = nonce(counter);
        byte[] result = new byte[body.length];
        int blockIndex = 1;
        for (int offset = 0; offset < body.length; offset += 16, blockIndex++) {
            byte[] block = new byte[16];
            block[0] = 1;
            System.arraycopy(nonce, 0, block, 1, nonce.length);
            block[15] = (byte) blockIndex;
            byte[] mask = aesBlock(sessionKey, block);
            int count = Math.min(16, body.length - offset);
            for (int index = 0; index < count; index++) {
                result[offset + index] = (byte) (body[offset + index] ^ mask[index]);
            }
        }
        return result;
    }

    private byte[] mac(int counter, byte[] plainFrame) throws Exception {
        byte[] nonce = nonce(counter);
        byte[] block = new byte[16];
        block[0] = 0x59;
        System.arraycopy(nonce, 0, block, 1, nonce.length);
        block[15] = (byte) (plainFrame.length - 3);
        byte[] state = aesBlock(sessionKey, block);

        byte[] header = Arrays.copyOfRange(plainFrame, 0, 3);
        state = aesBlock(sessionKey, xor(state, padded(header)));
        for (int offset = 3; offset < plainFrame.length; offset += 16) {
            int length = Math.min(16, plainFrame.length - offset);
            byte[] bodyBlock = new byte[16];
            System.arraycopy(plainFrame, offset, bodyBlock, 0, length);
            state = aesBlock(sessionKey, xor(state, bodyBlock));
        }

        block[0] = 1;
        block[15] = 0;
        byte[] mask = aesBlock(sessionKey, block);
        byte[] tag = new byte[4];
        for (int index = 0; index < tag.length; index++) {
            tag[index] = (byte) (state[index] ^ mask[index]);
        }
        return tag;
    }

    private byte[] nonce(int counter) {
        byte[] nonce = new byte[13];
        nonce[2] = (byte) (counter >>> 8);
        nonce[3] = (byte) counter;
        System.arraycopy(authParameter, 0, nonce, 4, 8);
        return nonce;
    }

    private void requireSession() {
        if (sessionKey == null || authParameter == null) {
            throw new IllegalStateException("Encryption2 session has not been established");
        }
    }

    private static void requireFrame(byte[] frame) {
        if (frame.length < 3 || frame[0] != 0x5A || frame[1] != (byte) 0xA5) {
            throw new IllegalArgumentException("Invalid Ninebot plain frame");
        }
    }

    private static void requireLength(byte[] value, int length, String label) {
        if (value == null || value.length != length) {
            throw new IllegalArgumentException(label + " must be " + length + " bytes");
        }
    }

    private static byte[] ascii(String value) {
        String safe = value == null ? "" : value;
        byte[] output = new byte[safe.length()];
        for (int index = 0; index < safe.length(); index++) {
            int codePoint = safe.codePointAt(index);
            output[index] = codePoint <= 0x7F ? (byte) codePoint : (byte) '?';
        }
        return output;
    }

    private static SecretKeySpec keyFromDigest(byte[] digest) {
        return new SecretKeySpec(Arrays.copyOf(digest, 16), "AES");
    }

    private static byte[] aesBlock(SecretKeySpec key, byte[] block) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/ECB/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key);
        return cipher.doFinal(block);
    }

    private static byte[] sha1(byte[] data) throws Exception {
        return MessageDigest.getInstance("SHA-1").digest(data);
    }

    private static byte[] padded(byte[] source) {
        byte[] result = new byte[16];
        System.arraycopy(source, 0, result, 0, Math.min(source.length, result.length));
        return result;
    }

    private static byte[] xor(byte[] left, byte[] right) {
        if (left.length != right.length) {
            throw new IllegalArgumentException("XOR inputs must have the same length");
        }
        byte[] result = new byte[left.length];
        for (int index = 0; index < result.length; index++) {
            result[index] = (byte) (left[index] ^ right[index]);
        }
        return result;
    }

    private static byte[] concat(byte[]... values) {
        int length = 0;
        for (byte[] value : values) {
            length += value.length;
        }
        byte[] result = new byte[length];
        int offset = 0;
        for (byte[] value : values) {
            System.arraycopy(value, 0, result, offset, value.length);
            offset += value.length;
        }
        return result;
    }

    private static byte[] hex(String value) {
        byte[] result = new byte[value.length() / 2];
        for (int index = 0; index < result.length; index++) {
            result[index] = (byte) Integer.parseInt(
                    value.substring(index * 2, index * 2 + 2),
                    16
            );
        }
        return result;
    }

    static byte[] randomBytes(int length) {
        byte[] output = new byte[length];
        new SecureRandom().nextBytes(output);
        return output;
    }

    static final class DecryptedFrame {
        final int counter;
        final boolean valid;
        final byte[] plain;

        DecryptedFrame(int counter, boolean valid, byte[] plain) {
            this.counter = counter;
            this.valid = valid;
            this.plain = plain;
        }
    }
}
