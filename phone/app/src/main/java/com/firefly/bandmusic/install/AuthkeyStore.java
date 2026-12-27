package com.firefly.bandmusic.install;

import android.content.ClipboardManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * 密钥（authkey）保存：Android Keystore AES-GCM 加密存 SharedPreferences，
 * 逻辑移植自 minstall AuthkeyReader.kt（只保留剪贴板 + Keystore 两档，
 * 不申请「所有文件访问」权限）。密钥不进日志、不上传。
 */
public final class AuthkeyStore {
    private static final String PREFS = "bandmusic_secure";
    private static final String KEY_CIPHERTEXT = "authkey_ciphertext";
    private static final String KEY_IV = "authkey_iv";
    private static final String KEY_ALIAS = "bandmusic_authkey";
    private static final String ANDROID_KEYSTORE = "AndroidKeyStore";

    private AuthkeyStore() {}

    public static String readSaved(Context ctx) {
        try {
            SharedPreferences prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            String ciphertext = prefs.getString(KEY_CIPHERTEXT, null);
            String iv = prefs.getString(KEY_IV, null);
            if (ciphertext == null || iv == null) return null;
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(),
                    new GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)));
            String value = new String(
                    cipher.doFinal(Base64.decode(ciphertext, Base64.NO_WRAP)),
                    StandardCharsets.UTF_8);
            return WearProtocol.parseAuthkey(value) != null ? value.toLowerCase() : null;
        } catch (Exception e) {
            return null;
        }
    }

    public static boolean save(Context ctx, String value) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey());
            byte[] ciphertext = cipher.doFinal(value.getBytes(StandardCharsets.UTF_8));
            return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putString(KEY_CIPHERTEXT, Base64.encodeToString(ciphertext, Base64.NO_WRAP))
                    .putString(KEY_IV, Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP))
                    .commit();
        } catch (Exception e) {
            return false;
        }
    }

    public static void clear(Context ctx) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .remove(KEY_CIPHERTEXT).remove(KEY_IV).apply();
    }

    /** 剪贴板中的 32 位密钥（或含 encryptKey 的日志片段）；无则 null。 */
    public static String fromClipboard(Context ctx) {
        try {
            ClipboardManager cm =
                    (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null || cm.getPrimaryClip() == null
                    || cm.getPrimaryClip().getItemCount() == 0) return null;
            CharSequence text = cm.getPrimaryClip().getItemAt(0).coerceToText(ctx);
            return text == null ? null : WearProtocol.extractAuthkey(text.toString());
        } catch (Exception e) {
            return null;
        }
    }

    private static SecretKey getOrCreateKey() throws Exception {
        KeyStore keyStore = KeyStore.getInstance(ANDROID_KEYSTORE);
        keyStore.load(null);
        SecretKey existing = (SecretKey) keyStore.getKey(KEY_ALIAS, null);
        if (existing != null) return existing;
        KeyGenerator generator =
                KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE);
        generator.init(new KeyGenParameterSpec.Builder(KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build());
        return generator.generateKey();
    }
}
