package com.tracedebug;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.SecureRandom;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

final class PairingKeyStore {
    private static final String ANDROID_KEYSTORE = "AndroidKeyStore";
    private static final String KEY_ALIAS = "ninebot_tft_pairing_v2";
    private static final String PREFS = "ninebot_pairing_keys";

    private final SharedPreferences preferences;

    PairingKeyStore(Context context) {
        preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    void save(String deviceAddress, byte[] key16) throws Exception {
        if (key16 == null || key16.length != 16) {
            throw new IllegalArgumentException("Pairing key must be 16 bytes");
        }
        byte[] iv = new byte[12];
        new SecureRandom().nextBytes(iv);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey(), new GCMParameterSpec(128, iv));
        byte[] ciphertext = cipher.doFinal(key16);
        byte[] blob = new byte[iv.length + ciphertext.length];
        System.arraycopy(iv, 0, blob, 0, iv.length);
        System.arraycopy(ciphertext, 0, blob, iv.length, ciphertext.length);
        preferences.edit()
                .putString(preferenceKey(deviceAddress), Base64.encodeToString(blob, Base64.NO_WRAP))
                .apply();
    }

    byte[] load(String deviceAddress) {
        String encoded = preferences.getString(preferenceKey(deviceAddress), null);
        if (encoded == null) {
            return null;
        }
        try {
            byte[] blob = Base64.decode(encoded, Base64.NO_WRAP);
            if (blob.length < 29) {
                return null;
            }
            byte[] iv = new byte[12];
            System.arraycopy(blob, 0, iv, 0, iv.length);
            byte[] ciphertext = new byte[blob.length - iv.length];
            System.arraycopy(blob, iv.length, ciphertext, 0, ciphertext.length);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), new GCMParameterSpec(128, iv));
            return cipher.doFinal(ciphertext);
        } catch (Exception ignored) {
            return null;
        }
    }

    private SecretKey getOrCreateKey() throws Exception {
        KeyStore keyStore = KeyStore.getInstance(ANDROID_KEYSTORE);
        keyStore.load(null);
        if (keyStore.containsAlias(KEY_ALIAS)) {
            return (SecretKey) keyStore.getKey(KEY_ALIAS, null);
        }
        KeyGenerator generator = KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES,
                ANDROID_KEYSTORE
        );
        generator.init(new KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT
        )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                // The app stores a caller-generated 12-byte IV alongside the
                // ciphertext. Android Keystore otherwise rejects init() with
                // "Caller-provided IV not permitted".
                .setRandomizedEncryptionRequired(false)
                .build());
        return generator.generateKey();
    }

    private static String preferenceKey(String address) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(address.getBytes(StandardCharsets.US_ASCII));
            StringBuilder builder = new StringBuilder();
            for (int index = 0; index < 12; index++) {
                builder.append(String.format("%02x", digest[index] & 0xFF));
            }
            return builder.toString();
        } catch (Exception exception) {
            return "device";
        }
    }
}
