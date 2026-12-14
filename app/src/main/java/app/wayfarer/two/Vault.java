package app.wayfarer.two;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.SecureRandom;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.json.JSONObject;

/** Everything secret or persistent: the pairing (encrypted with Android Keystore), location encryption, and small flags. */
final class Vault {
    private static final int B64 = Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING;
    private static final String ALIAS = "wayfarer";
    private static final SecureRandom RNG = new SecureRandom();
    private static volatile JSONObject cachedPair;
    private static boolean pairLoaded;
    private static String cachedKeyText;
    private static SecretKey cachedPairKey;

    static String encode(byte[] bytes) { return Base64.encodeToString(bytes, B64); }
    static byte[] decode(String text) { return Base64.decode(text, B64); }
    static String random() { byte[] bytes = new byte[32]; RNG.nextBytes(bytes); return encode(bytes); }

    private static SecretKey storageKey() throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (!store.containsAlias(ALIAS)) {
            KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
            generator.init(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
            generator.generateKey();
        }
        return (SecretKey) store.getKey(ALIAS, null);
    }

    /** AES-256-GCM. Output is a random 12-byte nonce followed by the ciphertext and tag. */
    private static byte[] seal(byte[] plain, SecretKey key, String context) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key);
        cipher.updateAAD(context.getBytes("UTF-8"));
        byte[] iv = cipher.getIV();
        if (iv == null || iv.length != 12) throw new GeneralSecurityException("Unexpected IV length");
        byte[] encrypted = cipher.doFinal(plain), all = new byte[12 + encrypted.length];
        System.arraycopy(iv, 0, all, 0, 12);
        System.arraycopy(encrypted, 0, all, 12, encrypted.length);
        return all;
    }

    private static byte[] open(byte[] all, SecretKey key, String context) throws Exception {
        if (all.length < 28) throw new SecurityException("Invalid encrypted data");
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, all, 0, 12));
        cipher.updateAAD(context.getBytes("UTF-8"));
        return cipher.doFinal(all, 12, all.length - 12);
    }

    // ---- Pairing: {server, id, device, slot, key}, or an empty object when not paired ----

    static synchronized JSONObject load(Context c) throws Exception {
        if (!pairLoaded) {
            String stored = state(c).getBoolean("pairMigrated", false) ? state(c).getString("pair", null)
                : c.getSharedPreferences("vault", 0).getString("pair", null);
            cachedPair = stored == null ? new JSONObject() : new JSONObject(new String(open(decode(stored), storageKey(), "settings"), "UTF-8"));
            pairLoaded = true;
        }
        return new JSONObject(cachedPair.toString());
    }

    static synchronized void save(Context c, JSONObject pairing) throws Exception {
        String raw = pairing.toString();
        String sealed = encode(seal(raw.getBytes("UTF-8"), storageKey(), "settings"));
        if (!replacement(c).putString("pair", sealed).commit()) throw new Exception("Could not save the pairing.");
        cachedPair = new JSONObject(raw);
        pairLoaded = true;
        c.getSharedPreferences("vault", 0).edit().remove("pair").apply();
    }

    // One preferences transaction replaces the encrypted pairing and its dependent flags.
    private static SharedPreferences.Editor replacement(Context c) {
        return state(c).edit().putBoolean("pairMigrated", true).remove("sharing").remove("gone").remove("peerSeq");
    }

    static boolean current(JSONObject pairing) {
        JSONObject saved = cachedPair;
        return saved != null && saved.has("device") && saved.optString("device").equals(pairing.optString("device"));
    }

    static synchronized void forget(Context c) {
        replacement(c).remove("pair").apply();
        cachedPair = new JSONObject();
        pairLoaded = true;
        cachedKeyText = null;
        cachedPairKey = null;
        c.getSharedPreferences("vault", 0).edit().remove("pair").apply();
    }

    // ---- Location encryption. The pair id and the sender's seat are bound into each message,
    //      so a message can't be passed off as coming from the other seat or another pair. ----

    private static synchronized SecretKey pairKey(JSONObject pairing) throws Exception {
        String keyText = pairing.getString("key");
        if (cachedPairKey != null && keyText.equals(cachedKeyText)) return cachedPairKey;
        byte[] raw = decode(keyText);
        if (raw.length != 32) throw new GeneralSecurityException("Invalid pairing key");
        cachedPairKey = new SecretKeySpec(raw, "AES");
        cachedKeyText = keyText;
        return cachedPairKey;
    }

    static String encrypt(JSONObject pairing, JSONObject position) throws Exception {
        return encode(seal(position.toString().getBytes("UTF-8"), pairKey(pairing), pairing.getString("id") + ":" + pairing.getInt("slot")));
    }

    static JSONObject decrypt(JSONObject pairing, String box) throws Exception {
        return new JSONObject(new String(open(decode(box), pairKey(pairing), pairing.getString("id") + ":" + (1 - pairing.getInt("slot"))), "UTF-8"));
    }

    // ---- Small persistent state ----

    private static SharedPreferences state(Context c) { return c.getSharedPreferences("state", 0); }

    /** A number that only ever grows, even across restarts and clock changes. */
    static synchronized long sequence(Context c) {
        long next = Math.max(System.currentTimeMillis(), state(c).getLong("seq", 0) + 1);
        state(c).edit().putLong("seq", next).commit();
        return next;
    }

    static long peerSeq(Context c) { return state(c).getLong("peerSeq", 0); }
    static synchronized void peerSeq(Context c, JSONObject pairing, long value) { if (current(pairing)) state(c).edit().putLong("peerSeq", value).apply(); }

    static synchronized boolean markGone(Context c, JSONObject pairing) {
        if (!current(pairing)) return false;
        state(c).edit().putBoolean("sharing", false).putBoolean("gone", true).apply();
        return true;
    }

    /** True while this person has chosen to share. Only an explicit Stop (or a lost pair) clears it. */
    static boolean enabled(Context c) { return state(c).getBoolean("sharing", false); }
    static void enabled(Context c, boolean on) { state(c).edit().putBoolean("sharing", on).apply(); }

    /** True once the server has said this pair no longer exists. */
    static boolean gone(Context c) { return state(c).getBoolean("gone", false); }
    static void gone(Context c, boolean value) { state(c).edit().putBoolean("gone", value).apply(); }

    /** Resume sharing by itself after the phone restarts. */
    static boolean alwaysOn(Context c) { return state(c).getBoolean("alwaysOn", false); }
    static void alwaysOn(Context c, boolean on) { state(c).edit().putBoolean("alwaysOn", on).apply(); }

    /** Use GPS for precise fixes (more battery) instead of the balanced mode. */
    static boolean precise(Context c) { return state(c).getBoolean("precise", true); }
    static void precise(Context c, boolean on) { state(c).edit().putBoolean("precise", on).apply(); }
}
