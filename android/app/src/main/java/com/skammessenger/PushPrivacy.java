package com.skammessenger;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.json.JSONObject;

/**
 * Message notifications that name the sender without Google learning who wrote to whom (UI audit S11-02).
 *
 * The phone keeps its own random 32-byte notification key and gives it to the server once (register_push_token).
 * For each message the server seals only { s: sender account, g: group id } with that key (AES-256-GCM, server/push.js
 * sealPushMeta); FCM carries ciphertext. Here the phone opens it and looks the name up in its own copy of the contact
 * names, written by the app while it is unlocked. Message text is never involved: the message keys stay locked
 * behind the account password.
 *
 * Both the notification key and the names are stored wrapped by an Android Keystore key that needs no user
 * authentication, so they can be used while the app is closed; they never leave the app's private storage except the
 * notification key itself, which the server needs to seal.
 */
final class PushPrivacy {
    private static final String PREFS = "skam_push_privacy";
    private static final String WRAP_ALIAS = "skam_push_wrap_v1";
    private static final byte[] META_AAD = "SKAM-push-meta-v1".getBytes(StandardCharsets.UTF_8);
    // A call's sealed caller has its own AAD (server/push.js): a message box can never pass for a call's.
    private static final byte[] CALL_AAD = "SKAM-push-call-v1".getBytes(StandardCharsets.UTF_8);
    static final Pattern CHAT = Pattern.compile("^(dm:[A-Za-z0-9_-]{43}|group:[0-9]{1,12})$");
    private static final Pattern ACCOUNT = Pattern.compile("^[A-Za-z0-9_-]{43}$");

    private PushPrivacy() {}

    /** This phone's notification key, created on first use. */
    static synchronized byte[] key(Context context) throws Exception {
        SharedPreferences prefs = prefs(context);
        String wrapped = prefs.getString("key", null);
        if (wrapped != null) {
            // Restored from a backup onto another phone the Keystore key is gone: start a new notification key
            // (the app registers it again on the next start).
            try { byte[] raw = unwrap(wrapped); if (raw.length == 32) return raw; } catch (Exception ignored) {}
        }
        byte[] raw = new byte[32];
        new SecureRandom().nextBytes(raw);
        prefs.edit().putString("key", wrap(raw)).apply();
        return raw;
    }

    /** Opens a sealed { s, g } with this phone's key; null if it is not ours or not well formed. */
    static JSONObject open(Context context, String box) {
        try { return openWith(key(context), box); } catch (Exception e) { return null; }
    }

    /** A call wake's sealed { s } with this phone's key; null if it is not ours, not a call's or not well formed. */
    static JSONObject openCall(Context context, String box) {
        try {
            String plain = openPlain(key(context), box, CALL_AAD);
            if (plain == null) return null;
            JSONObject meta = new JSONObject(plain);
            return ACCOUNT.matcher(meta.optString("s", "")).matches() && meta.length() == 1 ? meta : null;
        } catch (Exception e) { return null; }
    }

    static JSONObject openWith(byte[] key, String box) throws Exception {
        String plain = openPlain(key, box);
        if (plain == null) return null;
        JSONObject meta = new JSONObject(plain);
        if (!ACCOUNT.matcher(meta.optString("s", "")).matches()) return null;
        if (meta.has("g") && (!(meta.opt("g") instanceof Number) || meta.optLong("g", -1) < 0)) return null;
        return meta;
    }

    /** The format check, a pure function so it can be checked against the server's sealing (PushPrivacyFormatTest). */
    static String openPlain(byte[] key, String box) { return openPlain(key, box, META_AAD); }

    static String openPlain(byte[] key, String box, byte[] aad) {
        try {
            byte[] raw = base64url(box);
            if (raw == null || raw.length < 12 + 16 + 2 || raw.length > 1024) return null;
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, raw, 0, 12));
            cipher.updateAAD(aad);
            return new String(cipher.doFinal(raw, 12, raw.length - 12), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
    }

    // base64url without padding (the server's Buffer.toString("base64url")); null on any other character.
    static byte[] base64url(String text) {
        if (text == null || text.length() > 2048) return null;
        int bits = 0, value = 0, at = 0;
        byte[] out = new byte[text.length() * 3 / 4 + 1];
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            int v = c >= 'A' && c <= 'Z' ? c - 'A' : c >= 'a' && c <= 'z' ? c - 'a' + 26 : c >= '0' && c <= '9' ? c - '0' + 52 : c == '-' ? 62 : c == '_' ? 63 : -1;
            if (v < 0) return null;
            value = (value << 6) | v; bits += 6;
            if (bits >= 8) { bits -= 8; out[at++] = (byte) ((value >> bits) & 0xFF); }
        }
        return Arrays.copyOf(out, at);
    }

    /** Contact and group names for notifications: { "<account>": "Имя", "g:<id>": "Группа" }. */
    static synchronized void setNames(Context context, JSONObject names) throws Exception {
        prefs(context).edit().putString("names", wrap(names.toString().getBytes(StandardCharsets.UTF_8))).apply();
    }

    static synchronized JSONObject names(Context context) {
        try {
            String wrapped = prefs(context).getString("names", null);
            return wrapped == null ? new JSONObject() : new JSONObject(new String(unwrap(wrapped), StandardCharsets.UTF_8));
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    // Chats this phone has shown a notification for: only those may be opened from a tap (another app cannot make
    // SKAM open an arbitrary conversation with a crafted intent).
    static synchronized void rememberPosted(Context context, String chat) {
        Set<String> posted = new HashSet<>(prefs(context).getStringSet("posted", new HashSet<>()));
        posted.add(chat);
        if (posted.size() > 200) posted.clear();
        prefs(context).edit().putStringSet("posted", posted).apply();
    }

    static synchronized boolean wasPosted(Context context, String chat) {
        return prefs(context).getStringSet("posted", new HashSet<>()).contains(chat);
    }

    static synchronized void forgetPosted(Context context, String chat) {
        Set<String> posted = new HashSet<>(prefs(context).getStringSet("posted", new HashSet<>()));
        if (posted.remove(chat)) prefs(context).edit().putStringSet("posted", posted).apply();
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static SecretKey wrapKey() throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (!store.containsAlias(WRAP_ALIAS)) {
            KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
            generator.init(new KeyGenParameterSpec.Builder(WRAP_ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
            generator.generateKey();
        }
        return ((KeyStore.SecretKeyEntry) store.getEntry(WRAP_ALIAS, null)).getSecretKey();
    }

    private static String wrap(byte[] plain) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, wrapKey());
        byte[] iv = cipher.getIV(), body = cipher.doFinal(plain);
        byte[] out = Arrays.copyOf(iv, iv.length + body.length);
        System.arraycopy(body, 0, out, iv.length, body.length);
        return Base64.encodeToString(out, Base64.NO_WRAP);
    }

    private static byte[] unwrap(String wrapped) throws Exception {
        byte[] raw = Base64.decode(wrapped, Base64.NO_WRAP);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, wrapKey(), new GCMParameterSpec(128, raw, 0, 12));
        return cipher.doFinal(raw, 12, raw.length - 12);
    }
}
