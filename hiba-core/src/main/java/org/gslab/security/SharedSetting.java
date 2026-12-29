package org.gslab.security;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.gslab.tpm.TPMService;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.web3j.crypto.Credentials;

/**
 * 節點之間互傳的共用設定（例如 AI 模型的網址與 API key）的格式：管理員私鑰簽章、為每台各自加密。
 * 只有格式與密碼運算，不碰網路和檔案；同步見 {@link SettingSync}，發布見 {@link SettingTool}。
 * <ul>
 * <li>節點聲明：TPM 簽章金鑰只能簽、不能解密，所以每台另外有一把 X25519 金鑰，由 TPM 簽「這把是我的」。</li>
 * <li>設定：每個收件節點用一次性的 X25519 金鑰 + HKDF-SHA256 + AES-256-GCM 加密；整份由管理員私鑰簽章
 *     （和 jar 發版同一把，見 {@link JarSignature}）。</li>
 * </ul>
 */
public final class SharedSetting {

    public static final String FORMAT = "HIBA-SETTING-V1";
    static final String KEY_FORMAT = "HiBA-setting-key:v1";
    public static final String AI_MODEL = "ai-model";
    /** 時間戳最多可以比現在晚多少（時鐘誤差）；更晚的拒絕，否則會擋住之後所有的更新 */
    static final long MAX_FUTURE_MS = 10 * 60 * 1000L;

    private static final SecureRandom RANDOM = new SecureRandom();

    private SharedSetting() {}

    // ============ 節點聲明 ============

    /** 節點聲明被 TPM 簽的文字 */
    static String announcementText(JSONObject a) {
        return String.join("\n", KEY_FORMAT, line(a, "ek"), line(a, "name"), line(a, "group"), line(a, "pub"),
                line(a, "state"), "active=" + a.getLong("active"), "timestamp=" + a.getLong("timestamp"));
    }

    /** 一行一個欄位；值裡有換行等控制字元就拒絕，避免欄位互相冒充 */
    private static String line(JSONObject o, String field) {
        String v = o.getString(field);
        if (v.length() > 256 || v.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("invalid " + field);
        }
        return field + "=" + v;
    }

    /** @return null 表示有效，否則為原因 */
    static String checkAnnouncement(JSONObject a, PublicKey tpmKey, long now) {
        try {
            if (a.getLong("timestamp") > now + MAX_FUTURE_MS) {
                return "timestamp is in the future";
            }
            byte[] text = announcementText(a).getBytes(StandardCharsets.UTF_8);
            byte[] sig = Base64.getDecoder().decode(a.getString("signature"));
            if (!TPMService.verifyWithJavaCrypto(tpmKey, text, sig)) {
                return "TPM signature does not match";
            }
            publicKey(a.getString("pub"));
            return null;
        } catch (JSONException | IllegalArgumentException | GeneralSecurityException e) {
            return "malformed announcement: " + e.getMessage();
        }
    }

    // ============ 設定 ============

    static String settingText(JSONObject s) {
        StringBuilder r = new StringBuilder();
        JSONArray list = s.getJSONArray("recipients");
        for (int i = 0; i < list.length(); i++) {
            JSONObject o = list.getJSONObject(i);
            r.append(line(o, "ek")).append('\n').append(line(o, "epk")).append('\n').append(line(o, "nonce"))
                    .append("\ndata=").append(HexFormat.of().formatHex(sha256(o.getString("data")))).append('\n');
        }
        return String.join("\n", FORMAT, line(s, "name"), line(s, "group"), "signedAt=" + s.getLong("signedAt"),
                "undo=" + s.getLong("undo"), "recipients=" + HexFormat.of().formatHex(sha256(r.toString())));
    }

    /**
     * 為每個收件節點加密並簽章。
     *
     * @param undo 大於 0：不帶內容，要求節點取消這個時間簽的設定、換回之前的
     */
    static JSONObject create(String name, String group, JSONObject payload, long undo, List<JSONObject> recipients,
            Credentials admin, long signedAt) throws GeneralSecurityException {
        JSONArray list = new JSONArray();
        for (JSONObject a : recipients) {
            list.put(encrypt(aad(name, group, signedAt, a.getString("ek")), a.getString("ek"), a.getString("pub"),
                    payload.toString().getBytes(StandardCharsets.UTF_8)));
        }
        JSONObject s = new JSONObject().put("format", FORMAT).put("name", name).put("group", group)
                .put("signedAt", signedAt).put("undo", undo).put("recipients", list);
        return s.put("signature", JarSignature.signText(settingText(s), admin));
    }

    /** @return null 表示有效，否則為原因 */
    static String checkSetting(JSONObject s, List<String> trusted, long now) {
        try {
            if (!FORMAT.equals(s.getString("format"))) {
                return "unknown format";
            }
            if (s.getLong("signedAt") > now + MAX_FUTURE_MS) {
                return "signed in the future";
            }
            String signer = JarSignature.signerOf(settingText(s), s.getString("signature"));
            return trusted.stream().anyMatch(t -> t.equalsIgnoreCase(signer)) ? null
                    : "signed by " + signer + ", which is not a trusted key";
        } catch (JSONException | IllegalArgumentException | java.security.SignatureException e) {
            return "malformed setting: " + e.getMessage();
        }
    }

    /** 解開給這台的內容；沒有給這台時回傳 null */
    static JSONObject open(JSONObject s, String ek, KeyPair mine) throws GeneralSecurityException {
        JSONArray list = s.getJSONArray("recipients");
        for (int i = 0; i < list.length(); i++) {
            JSONObject o = list.getJSONObject(i);
            if (ek.equals(o.getString("ek"))) {
                byte[] aad = aad(s.getString("name"), s.getString("group"), s.getLong("signedAt"), ek);
                byte[] epk = b64(o.getString("epk"));
                byte[] key = deriveKey(mine.getPrivate(), publicKey(o.getString("epk")), epk,
                        mine.getPublic().getEncoded(), aad);
                return new JSONObject(new String(
                        gcm(Cipher.DECRYPT_MODE, key, b64(o.getString("nonce")), aad, b64(o.getString("data"))),
                        StandardCharsets.UTF_8));
            }
        }
        return null;
    }

    private static JSONObject encrypt(byte[] aad, String ek, String pub, byte[] plain) throws GeneralSecurityException {
        KeyPair once = newKeyPair();
        PublicKey to = publicKey(pub);
        byte[] epk = once.getPublic().getEncoded();
        byte[] key = deriveKey(once.getPrivate(), to, epk, to.getEncoded(), aad);
        byte[] nonce = new byte[12];
        RANDOM.nextBytes(nonce);
        return new JSONObject().put("ek", ek).put("epk", b64(epk)).put("nonce", b64(nonce))
                .put("data", b64(gcm(Cipher.ENCRYPT_MODE, key, nonce, aad, plain)));
    }

    private static byte[] aad(String name, String group, long signedAt, String ek) {
        return String.join("\n", FORMAT, name, group, Long.toString(signedAt), ek).getBytes(StandardCharsets.UTF_8);
    }

    /** X25519 → HKDF-SHA256（RFC 5869，一個區塊 32 bytes） */
    private static byte[] deriveKey(PrivateKey priv, PublicKey pub, byte[] epk, byte[] recipient, byte[] info)
            throws GeneralSecurityException {
        KeyAgreement ka = KeyAgreement.getInstance("X25519");
        ka.init(priv);
        ka.doPhase(pub, true);
        Mac mac = Mac.getInstance("HmacSHA256");
        byte[] salt = new byte[epk.length + recipient.length];
        System.arraycopy(epk, 0, salt, 0, epk.length);
        System.arraycopy(recipient, 0, salt, epk.length, recipient.length);
        mac.init(new SecretKeySpec(salt, "HmacSHA256"));
        byte[] prk = mac.doFinal(ka.generateSecret());
        mac.init(new SecretKeySpec(prk, "HmacSHA256"));
        mac.update(info);
        mac.update((byte) 1);
        return mac.doFinal();
    }

    private static byte[] gcm(int mode, byte[] key, byte[] nonce, byte[] aad, byte[] in) throws GeneralSecurityException {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
        c.updateAAD(aad);
        return c.doFinal(in);
    }

    static KeyPair newKeyPair() throws GeneralSecurityException {
        return KeyPairGenerator.getInstance("X25519").generateKeyPair();
    }

    static PublicKey publicKey(String base64) throws GeneralSecurityException {
        return KeyFactory.getInstance("X25519").generatePublic(new X509EncodedKeySpec(b64(base64)));
    }

    static PrivateKey privateKey(String base64) throws GeneralSecurityException {
        return KeyFactory.getInstance("X25519").generatePrivate(new PKCS8EncodedKeySpec(b64(base64)));
    }

    static String b64(byte[] b) {
        return Base64.getEncoder().encodeToString(b);
    }

    private static byte[] b64(String s) {
        return Base64.getDecoder().decode(s);
    }

    static byte[] sha256(String s) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
