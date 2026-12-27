package com.sshsaver;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.UUID;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** The one SSH machine we upload to. Secrets are stored encrypted with a key held by the Android Keystore. */
class Config {
    private static final String PREFS = "ssh";
    private static final String CIPHER = "AES/GCM/NoPadding";

    String host;
    int port = 22;
    String user;
    /** Either a password, or a private key with an optional passphrase. */
    String password;
    byte[] privateKey;
    String passphrase;
    /** What the user typed before {@link Ssh#setup}; the resolved absolute path after it. */
    String folder;
    /** Pinned host key, "type base64", and its "SHA256:..." fingerprint. Both set by {@link Ssh#setup}. */
    String hostKey;
    String fingerprint;

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** Cheap check: no decryption, safe on the main thread. */
    static boolean isConfigured(Context ctx) { return prefs(ctx).contains("secrets"); }

    /** Null if not configured, or if the secrets can't be decrypted any more (the user has to set up again). */
    static Config load(Context ctx) {
        SharedPreferences p = prefs(ctx);
        String secrets = p.getString("secrets", null);
        if (secrets == null) return null;
        try {
            JSONObject s = new JSONObject(new String(decrypt(secrets, p.getString("key_alias", null)), StandardCharsets.UTF_8));
            Config c = new Config();
            c.host = p.getString("host", null);
            c.port = p.getInt("port", 22);
            c.user = p.getString("user", null);
            c.folder = p.getString("folder", null);
            c.hostKey = p.getString("host_key", null);
            c.fingerprint = p.getString("fingerprint", null);
            c.password = s.has("password") ? s.getString("password") : null;
            c.privateKey = s.has("key") ? Base64.decode(s.getString("key"), Base64.NO_WRAP) : null;
            c.passphrase = s.has("passphrase") ? s.getString("passphrase") : null;
            return c;
        } catch (Exception e) {
            return null;
        }
    }

    /** Blocks (Keystore and disk): not for the main thread. */
    void save(Context ctx) {
        SharedPreferences p = prefs(ctx);
        String old = p.getString("key_alias", null);
        // A new key each time: a broken one can't get in the way, and a failed save leaves the stored login usable.
        String alias = "sshsaver-" + UUID.randomUUID(), secrets;
        try {
            JSONObject s = new JSONObject(); // put() skips null values
            s.put("password", password);
            s.put("key", privateKey == null ? null : Base64.encodeToString(privateKey, Base64.NO_WRAP));
            s.put("passphrase", passphrase);
            secrets = encrypt(s.toString().getBytes(StandardCharsets.UTF_8), alias);
        } catch (Exception e) {
            deleteKey(alias);
            throw new IllegalStateException("Can't encrypt the login (Android Keystore error)", e);
        }
        boolean saved = p.edit().clear()
                .putString("host", host).putInt("port", port).putString("user", user)
                .putString("folder", folder).putString("host_key", hostKey).putString("fingerprint", fingerprint)
                .putString("key_alias", alias).putString("secrets", secrets).commit();
        deleteKey(saved ? old : alias);
        if (!saved) throw new IllegalStateException("Can't save the settings");
    }

    static void clear(Context ctx) {
        SharedPreferences p = prefs(ctx);
        String alias = p.getString("key_alias", null);
        p.edit().clear().commit();
        deleteKey(alias);
    }

    private static void deleteKey(String alias) {
        if (alias == null) return;
        try {
            KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
            ks.load(null);
            ks.deleteEntry(alias);
        } catch (Exception ignored) {}
    }

    private static SecretKey createKey(String alias) throws Exception {
        KeyGenerator gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        gen.init(new KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build());
        return gen.generateKey();
    }

    /** "iv:ciphertext", both base64. The Keystore picks a fresh random IV each time. */
    private static String encrypt(byte[] plain, String alias) throws Exception {
        Cipher c = Cipher.getInstance(CIPHER);
        c.init(Cipher.ENCRYPT_MODE, createKey(alias));
        byte[] sealed = c.doFinal(plain);
        return Base64.encodeToString(c.getIV(), Base64.NO_WRAP) + ":" + Base64.encodeToString(sealed, Base64.NO_WRAP);
    }

    private static byte[] decrypt(String s, String alias) throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        SecretKey key = (SecretKey) ks.getKey(alias, null);
        if (key == null) throw new IllegalStateException("Keystore key is missing");
        int colon = s.indexOf(':');
        Cipher c = Cipher.getInstance(CIPHER);
        c.init(Cipher.DECRYPT_MODE, key,
                new GCMParameterSpec(128, Base64.decode(s.substring(0, colon), Base64.NO_WRAP)));
        return c.doFinal(Base64.decode(s.substring(colon + 1), Base64.NO_WRAP));
    }
}
