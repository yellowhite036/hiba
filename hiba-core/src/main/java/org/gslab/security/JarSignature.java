package org.gslab.security;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import org.json.JSONException;
import org.json.JSONObject;
import org.web3j.crypto.Credentials;
import org.web3j.crypto.Keys;
import org.web3j.crypto.Sign;
import org.web3j.utils.Numeric;

/**
 * jar 發版簽章：離線管理員私鑰簽「這個 jar 的 SHA-256、大小、簽章時間」，節點自動更新時驗證後才換版。
 * <p>
 * 這樣 accounting server（Pi）只負責放檔案：Pi 上的 HiBA 帳號被入侵、或下載途中被換檔（8092 是 HTTP），
 * 都沒辦法讓節點裝上沒有管理員簽章的 jar。簽章時間只能往後：節點拒絕比目前安裝版更早簽的 jar（防止被換回有漏洞的舊版），
 * 所以「回復上一版」也要重新簽一次（deploy_acct.sh --rollback 會做）。
 * </p>
 * <p>
 * 簽章檔（jar 旁邊的 {@code hiba-core-0.0.1.jar.sig}）是 JSON：
 * {@code {"format","file","sha256","size","signedAt","signer","signature"}}；
 * 被簽的內容是 {@link #message} 的文字，用 Ethereum personal_sign（EIP-191）簽，
 * 所以也能用 {@code cast wallet verify} 檢查。
 * </p>
 *
 * <pre>
 * 簽章（Pi，要 root 才讀得到私鑰）：
 *   sudo java -cp new.jar org.gslab.security.JarSignature sign new.jar /home/user/.hiba_admin.key new.jar.sig
 * 驗證（節點，用「目前安裝的」jar 來驗證新的 jar）：
 *   java -cp ~/HiBA/hiba-core-0.0.1.jar org.gslab.security.JarSignature verify new.jar new.jar.sig [目前安裝版的 .sig]
 *   結束碼 0＝通過、1＝不通過、2＝用法錯誤；最後一行是結果
 * </pre>
 */
public final class JarSignature {

    public static final String FORMAT = "HIBA-JAR-SIG-V1";

    /**
     * 可以簽發版的位址（離線管理員私鑰）。換私鑰時：先發一版同時列出新舊位址（用舊私鑰簽），
     * 之後的版本改用新私鑰簽，再發一版拿掉舊位址。
     */
    static final List<String> TRUSTED_SIGNERS = List.of("0xd98f37c898e311c40842e7ae00603c375d41bac5");

    private JarSignature() {}

    /** 被簽的文字（欄位順序固定） */
    static String message(String file, String sha256, long size, long signedAt) {
        return FORMAT + "\nfile=" + file + "\nsha256=" + sha256 + "\nsize=" + size + "\nsignedAt=" + signedAt;
    }

    static String sha256(Path f) throws IOException {
        try (InputStream in = Files.newInputStream(f)) {
            MessageDigest d = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                d.update(buf, 0, n);
            }
            return HexFormat.of().formatHex(d.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 用私鑰簽一個 jar；signedAt 是毫秒 */
    public static JSONObject sign(Path jar, Credentials key, long signedAt) throws IOException {
        String file = jar.getFileName().toString();
        String hash = sha256(jar);
        long size = Files.size(jar);
        String msg = message(file, hash, size, signedAt);
        return new JSONObject()
                .put("format", FORMAT)
                .put("file", file)
                .put("sha256", hash)
                .put("size", size)
                .put("signedAt", signedAt)
                .put("signer", key.getAddress().toLowerCase(Locale.ROOT))
                .put("signature", signText(msg, key));
    }

    /** 用管理員私鑰簽一段文字（EIP-191），回傳 65 bytes 的 0x 字串 */
    static String signText(String msg, Credentials key) {
        Sign.SignatureData s = Sign.signPrefixedMessage(msg.getBytes(StandardCharsets.UTF_8), key.getEcKeyPair());
        byte[] sig = new byte[65];
        System.arraycopy(s.getR(), 0, sig, 0, 32);
        System.arraycopy(s.getS(), 0, sig, 32, 32);
        sig[64] = s.getV()[0];
        return Numeric.toHexString(sig);
    }

    /** 這段文字是誰簽的（小寫 0x 位址） */
    static String signerOf(String msg, String signature) throws java.security.SignatureException {
        byte[] raw = Numeric.hexStringToByteArray(signature);
        if (raw.length != 65) {
            throw new IllegalArgumentException("signature must be 65 bytes");
        }
        byte v = raw[64];
        if (v < 27) {
            v += 27;
        }
        Sign.SignatureData sd = new Sign.SignatureData(v, Arrays.copyOfRange(raw, 0, 32), Arrays.copyOfRange(raw, 32, 64));
        BigInteger pub = Sign.signedPrefixedMessageToKey(msg.getBytes(StandardCharsets.UTF_8), sd);
        return "0x" + Keys.getAddress(pub).toLowerCase(Locale.ROOT);
    }

    /** 驗證結果；ok=false 時 reason 說明原因 */
    public record Result(boolean ok, String reason, String signer, long signedAt) {
        static Result fail(String reason) {
            return new Result(false, reason, null, 0);
        }
    }

    /**
     * @param jar 要安裝的 jar
     * @param sig 它的簽章檔內容
     * @param installed 目前安裝版的簽章檔內容；null＝沒有（第一次有簽章），不檢查降版
     */
    public static Result verify(Path jar, JSONObject sig, JSONObject installed, List<String> trusted) {
        try {
            if (!FORMAT.equals(sig.optString("format"))) {
                return Result.fail("unknown signature format '" + sig.optString("format") + "'");
            }
            String file = sig.getString("file");
            String hash = sig.getString("sha256").toLowerCase(Locale.ROOT);
            long size = sig.getLong("size");
            long signedAt = sig.getLong("signedAt");
            String actualHash = sha256(jar);
            long actualSize = Files.size(jar);
            if (actualSize != size || !actualHash.equals(hash)) {
                return Result.fail("jar does not match the signature (sha256 " + actualHash.substring(0, 12)
                        + "…, signed " + hash.substring(0, Math.min(12, hash.length())) + "…)");
            }
            String signer = signerOf(message(file, hash, size, signedAt), sig.getString("signature"));
            if (trusted.stream().noneMatch(t -> t.equalsIgnoreCase(signer))) {
                return Result.fail("signed by " + signer + ", which is not a trusted release key");
            }
            if (installed != null && installed.has("signedAt")) {
                long current = installed.getLong("signedAt");
                if (signedAt <= current) {
                    return Result.fail("signed at " + signedAt + ", not newer than the installed jar (" + current
                            + "); refusing a downgrade (re-sign to roll back)");
                }
            }
            return new Result(true, "ok", signer, signedAt);
        } catch (IOException e) {
            return Result.fail("cannot read jar: " + e.getMessage());
        } catch (JSONException | IllegalArgumentException | java.security.SignatureException e) {
            return Result.fail("malformed signature: " + e.getMessage());
        }
    }

    static Credentials readKey(Path keyFile) throws IOException {
        String hex = Files.readString(keyFile).replaceAll("\\s", "");
        if (!hex.startsWith("0x")) {
            hex = "0x" + hex;
        }
        if (!hex.matches("0x[0-9a-fA-F]{64}")) {
            throw new IOException("private key file is not 32 bytes of hex"); // 不把內容印出來
        }
        return Credentials.create(hex);
    }

    static JSONObject readJson(Path p) throws IOException {
        return new JSONObject(Files.readString(p));
    }

    public static void main(String[] args) {
        System.exit(run(args));
    }

    static int run(String[] args) {
        try {
            if (args.length == 4 && args[0].equals("sign")) {
                Path jar = Path.of(args[1]);
                Credentials key = readKey(Path.of(args[2]));
                JSONObject sig = sign(jar, key, System.currentTimeMillis());
                Files.writeString(Path.of(args[3]), sig.toString(2) + "\n");
                System.out.println("OK signed " + jar.getFileName() + " sha256 " + sig.getString("sha256").substring(0, 12)
                        + "… by " + sig.getString("signer") + " at " + sig.getLong("signedAt"));
                return 0;
            }
            if ((args.length == 3 || args.length == 4) && args[0].equals("verify")) {
                Path sigFile = Path.of(args[2]);
                if (!Files.isRegularFile(sigFile) || Files.size(sigFile) == 0) {
                    System.out.println("FAIL no signature file");
                    return 1;
                }
                JSONObject sig;
                try {
                    sig = readJson(sigFile);
                } catch (JSONException e) {
                    System.out.println("FAIL malformed signature file: " + e.getMessage());
                    return 1;
                }
                JSONObject installed = null;
                if (args.length == 4 && Files.isRegularFile(Path.of(args[3]))) {
                    try {
                        installed = readJson(Path.of(args[3]));
                    } catch (JSONException e) {
                        installed = null; // 目前安裝版的簽章檔壞了：不做降版檢查，只驗新版本身
                    }
                }
                Result r = verify(Path.of(args[1]), sig, installed, TRUSTED_SIGNERS);
                System.out.println(r.ok() ? "OK signer " + r.signer() + " signedAt " + r.signedAt() : "FAIL " + r.reason());
                return r.ok() ? 0 : 1;
            }
            System.out.println("usage: JarSignature sign <jar> <keyFile> <out.sig> | verify <jar> <jar.sig> [installed.sig]");
            return 2;
        } catch (IOException | RuntimeException e) {
            System.out.println("FAIL " + e);
            return 1;
        }
    }
}
