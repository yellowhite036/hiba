package org.gslab.security;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.PublicKey;
import java.security.Signature;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.gslab.sdns.HiBAInitial;
import org.gslab.security.TransferSecurityConfig.Mode;
import org.gslab.tpm.TPMService;
import org.json.JSONObject;

/**
 * 選舉廣播（multicast）的 TPM 簽章（C2 收尾）。
 *
 * <p>選舉廣播（init、brokerBroadcast、highestScoreBroadcast…）以前是明文，同網段任何機器都能假裝 broker、
 * 用高分廣播逼 broker 讓位或灌票。現在每則廣播加上：
 * <ul>
 * <li>{@code ek}：送出節點的 EK</li>
 * <li>{@code ts}：簽章時間（毫秒）</li>
 * <li>{@code sig}：TPM 對 {@link #payload} 的簽章（base64url、無補位：廣播格式用「,」「=」切字串，不能有這兩個字元）</li>
 * </ul>
 * 收到時確認：EK 在鏈上有效、簽章正確、時間差在 {@link #MAX_AGE_MS} 內；名稱已經綁定 EK 時
 * （{@link NodeIdentityBinding}）兩者要一致。
 *
 * <p>擋不了已登記的設備謊報分數（分數是自己報的）；同一則廣播在有效時間內被重送，內容不變，沒有影響。
 *
 * <p>env.json {@code TransferSecurity.electionAuth}：off | log | enforce，預設 log（只記錄、照常處理）。
 */
@Slf4j
public final class ElectionAuth {

    static final String PREFIX = "HIBA-MCAST-V1";
    static final String EK = "ek";
    static final String TS = "ts";
    static final String SIG = "sig";
    /** 收到的廣播最多這麼舊（或這麼「未來」）；同時是節點間時鐘差的容許值 */
    static final long MAX_AGE_MS = 120_000;
    /** 內容相同時沿用簽章的時間（init、broker 信標會連續送很多次，不用每次都叫 TPM） */
    static final long REUSE_MS = 30_000;
    /** 同一個來源、同一個原因的警告多久寫一次 */
    static final long WARN_EVERY_MS = 60_000;

    private static volatile Mode mode;
    // 測試可替換
    static volatile Supplier<TPMService> tpm = () -> HiBAInitial.tpmService;
    static volatile Function<String, Optional<PublicKey>> keyLookup = ChannelTls::publicKeyOf;
    static volatile Function<String, String> boundEk = name -> NodeIdentityBinding.get().boundEk(name);

    /** 最近簽過的內容 → 簽章（幾種廣播輪流送時都能沿用） */
    private static final Map<String, Signed> recentSigned = new ConcurrentHashMap<>();
    /** 驗證過的簽章 → 結果（null＝通過）。同一則廣播重送時不再驗一次 */
    private static final Map<String, String> verified = new ConcurrentHashMap<>();
    private static final Map<String, Long> lastWarn = new ConcurrentHashMap<>();
    private static volatile boolean warnedNoTpm;

    private record Signed(String content, long ts, String ek, String sig) {}

    private ElectionAuth() {}

    public static Mode mode() {
        Mode m = mode;
        if (m == null) {
            synchronized (ElectionAuth.class) {
                if (mode == null) {
                    mode = load("./env.json");
                }
                m = mode;
            }
        }
        return m;
    }

    static Mode load(String envJsonPath) {
        Mode m = Mode.LOG;
        try {
            JSONObject block = new JSONObject(Files.readString(Path.of(envJsonPath))).optJSONObject("TransferSecurity");
            m = Mode.parse(block == null ? null : block.optString("electionAuth", null), Mode.LOG);
        } catch (Exception e) {
            log.warn("[Election] Cannot read {}: {} — using electionAuth=log", envJsonPath, e.getMessage());
        }
        log.info("[Election] electionAuth={}", m.name().toLowerCase());
        return m;
    }

    /** 測試用 */
    static void setMode(Mode m) {
        mode = m;
    }

    /** 測試用 */
    static void reset() {
        recentSigned.clear();
        verified.clear();
        lastWarn.clear();
        warnedNoTpm = false;
    }

    // =====================================================================
    // 送出
    // =====================================================================

    /**
     * 回傳加上 ek、ts、sig 的新 Map（不改原本的）。electionAuth=off、沒有 TPM 或簽章失敗時原樣送出。
     */
    public static Map<String, Object> sign(Map<String, Object> msg) {
        if (mode() == Mode.OFF) {
            return msg;
        }
        TPMService t = tpm.get();
        if (t == null) {
            if (!warnedNoTpm) {
                warnedNoTpm = true;
                log.warn("[Election] This node has no TPM, election broadcasts are sent unsigned");
            }
            return msg;
        }
        Map<String, Object> out = new HashMap<>(msg);
        out.remove(EK);
        out.remove(TS);
        out.remove(SIG);
        String content = content(out);
        long now = System.currentTimeMillis();
        try {
            Signed s = recentSigned.get(content);
            if (s == null || now - s.ts > REUSE_MS || now < s.ts) {
                String ek = t.getEKFingerprint();
                byte[] sig = t.sign(payload(content, ek, now));
                s = new Signed(content, now, ek, Base64.getUrlEncoder().withoutPadding().encodeToString(sig));
                if (recentSigned.size() > 32) {
                    recentSigned.clear();
                }
                recentSigned.put(content, s);
            }
            out.put(EK, s.ek);
            out.put(TS, String.valueOf(s.ts));
            out.put(SIG, s.sig);
            return out;
        } catch (Exception e) {
            log.warn("[Election] Cannot sign election broadcast: {}", e.getMessage());
            return msg;
        }
    }

    // =====================================================================
    // 收到
    // =====================================================================

    /**
     * 依模式決定要不要處理這則廣播。
     *
     * @return true 表示照常處理
     */
    public static boolean admit(Map<String, Object> msg, String from) {
        Mode m = mode();
        if (m == Mode.OFF) {
            return true;
        }
        String reason = verify(msg, System.currentTimeMillis());
        if (reason == null) {
            return true;
        }
        String key = String.valueOf(msg.get("nodeName")) + '|' + reason.replaceAll("[0-9]+ ms", "");
        long now = System.currentTimeMillis();
        Long last = lastWarn.get(key);
        boolean warn = last == null || now - last >= WARN_EVERY_MS;
        if (warn) {
            lastWarn.put(key, now);
            if (lastWarn.size() > 1000) {
                lastWarn.entrySet().removeIf(e -> now - e.getValue() > WARN_EVERY_MS);
            }
        }
        if (m == Mode.ENFORCE) {
            if (warn) {
                log.warn("[Election] Rejected {} from {} ({}): {}", msg.get("mode"), msg.get("nodeName"), from, reason);
            }
            return false;
        }
        if (warn) {
            log.warn(
                    "[Election] Would reject (electionAuth=log) {} from {} ({}): {}",
                    msg.get("mode"),
                    msg.get("nodeName"),
                    from,
                    reason);
        }
        return true;
    }

    /** @return null 表示通過，否則為原因 */
    static String verify(Map<String, Object> msg, long now) {
        Object ekObj = msg.get(EK);
        Object tsObj = msg.get(TS);
        Object sigObj = msg.get(SIG);
        if (ekObj == null || tsObj == null || sigObj == null) {
            return "unsigned broadcast";
        }
        String ek = ekObj.toString();
        String sig = sigObj.toString();
        long ts;
        try {
            ts = Long.parseLong(tsObj.toString());
        } catch (NumberFormatException e) {
            return "bad timestamp";
        }
        if (Math.abs(now - ts) > MAX_AGE_MS) {
            return "broadcast is " + (now - ts) + " ms old (clock skew or replay)";
        }
        String nodeName = msg.get("nodeName") == null ? null : msg.get("nodeName").toString();
        String bound = nodeName == null ? null : boundEk.apply(nodeName);
        if (bound != null && !PeerPins.matches(bound, ek)) {
            return "name " + nodeName + " is bound to EK " + FileTransferAuth.shortId(bound) + ", but the broadcast is"
                    + " signed by EK " + FileTransferAuth.shortId(ek);
        }
        Map<String, Object> rest = new HashMap<>(msg);
        rest.remove(EK);
        rest.remove(TS);
        rest.remove(SIG);
        byte[] payload = payload(content(rest), ek, ts);
        String cacheKey = sig + '|' + content(rest);
        if (verified.containsKey(cacheKey)) {
            String r = verified.get(cacheKey);
            return r.isEmpty() ? null : r;
        }
        String result = check(ek, sig, payload);
        if (verified.size() > 2000) {
            verified.clear();
        }
        verified.put(cacheKey, result == null ? "" : result);
        return result;
    }

    private static String check(String ek, String sig, byte[] payload) {
        Optional<PublicKey> pk;
        try {
            pk = keyLookup.apply(ek);
        } catch (RuntimeException e) {
            pk = Optional.empty();
        }
        if (pk == null || pk.isEmpty()) {
            return "EK " + FileTransferAuth.shortId(ek) + " is not registered or is revoked";
        }
        try {
            Signature s = Signature.getInstance(TPMService.SIGNATURE_ALGORITHM);
            s.initVerify(pk.get());
            s.update(payload);
            if (!s.verify(Base64.getUrlDecoder().decode(sig))) {
                return "signature is invalid";
            }
        } catch (Exception e) {
            return "signature is invalid: " + e.getMessage();
        }
        return null;
    }

    /**
     * 簽章以外的欄位，依鍵排序。值先做和接收端 {@code DatagramChannelBuilder.converToMap} 相同的處理
     * （去掉空白與大括號），兩邊算出的內容才會一樣。
     */
    static String content(Map<String, Object> fields) {
        TreeMap<String, String> sorted = new TreeMap<>();
        for (Map.Entry<String, Object> e : fields.entrySet()) {
            sorted.put(normalize(e.getKey()), normalize(e.getValue()));
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : sorted.entrySet()) {
            sb.append(e.getKey()).append('=').append(e.getValue()).append('\n');
        }
        return sb.toString();
    }

    private static String normalize(Object o) {
        return String.valueOf(o).replace(" ", "").replace("{", "").replace("}", "");
    }

    static byte[] payload(String content, String ek, long ts) {
        return (PREFIX + '\n' + ek + '\n' + ts + '\n' + content).getBytes(UTF_8);
    }
}
