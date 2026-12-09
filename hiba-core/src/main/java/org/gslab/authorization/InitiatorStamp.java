package org.gslab.authorization;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import org.json.JSONObject;

/**
 * 發起憑據：發起任務的設備用自己的 TPM 簽「我在這個時間發起了這個請求」。
 *
 * <p>以前授權憑證只記錄分派任務的 broker（requester），Validator 不知道任務真正是誰發起的；
 * 請求往上轉送時每一層也只驗證直接相連的上一台。現在：</p>
 * <ol>
 * <li>發起端（{@code App.sendRequest}，請求要送給 broker 時）建立並簽章，放在請求的 {@link #KEY} 欄位</li>
 * <li>broker 分派時把它放進送給執行節點的任務 Map（同一個 {@link #KEY}）。授權憑證的 taskDigest 涵蓋整個任務 Map，
 *     所以 Validator 的簽章也涵蓋這份憑據；下層 broker 再分派時沿用</li>
 * <li>Validator 簽章前、執行節點執行前各自檢查（{@link AuthorizationService#initiatorProblem}）</li>
 * </ol>
 * 只用 String／Long，舊版節點會把它當成一般任務欄位忽略。
 */
public final class InitiatorStamp {

    public static final String KEY = "initiator";
    static final String PAYLOAD_VERSION = "HIBA-INIT-V1";

    @FunctionalInterface
    public interface Signer {
        byte[] sign(byte[] data) throws Exception;
    }

    String initiatorId; // 發起設備的 EK fingerprint
    String initiatorNode;
    String requestId;
    String requestName;
    String serviceName;
    String paramsDigest; // 發起時請求內容的 SHA-256（之後稽核用）
    long issuedAt;
    String signature = "";

    /** 被簽的內容（不含簽章） */
    public byte[] signingPayload() {
        return String.join(
                        "\n",
                        PAYLOAD_VERSION,
                        initiatorId,
                        initiatorNode,
                        requestId,
                        requestName,
                        serviceName,
                        paramsDigest,
                        Long.toString(issuedAt))
                .getBytes(StandardCharsets.UTF_8);
    }

    /**
     * @param request 要送出的請求內容（會忽略其中的 {@link #KEY} 與授權憑證）
     */
    public static InitiatorStamp create(
            String initiatorId, String initiatorNode, Map<String, Object> request, long now, Signer signer)
            throws Exception {
        InitiatorStamp s = new InitiatorStamp();
        s.initiatorId = str(initiatorId);
        s.initiatorNode = str(initiatorNode);
        s.requestId = str(request.get("requestId"));
        s.requestName = str(request.get("requestName"));
        s.serviceName = str(request.get("serviceName"));
        s.paramsDigest = paramsDigest(request);
        s.issuedAt = now;
        s.signature = java.util.Base64.getEncoder().encodeToString(signer.sign(s.signingPayload()));
        return s;
    }

    static String paramsDigest(Map<String, Object> request) {
        Map<String, Object> copy = new HashMap<>(request);
        copy.remove(KEY);
        return AuthorizationCertificate.taskDigest(copy); // taskDigest 本身會排除授權憑證
    }

    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("initiatorId", initiatorId);
        m.put("initiatorNode", initiatorNode);
        m.put("requestId", requestId);
        m.put("requestName", requestName);
        m.put("serviceName", serviceName);
        m.put("paramsDigest", paramsDigest);
        m.put("issuedAt", issuedAt);
        m.put("signature", signature);
        return m;
    }

    /** @return 不是 Map 時回傳 null */
    public static InitiatorStamp fromObject(Object o) {
        if (o instanceof JSONObject j) {
            o = j.toMap();
        }
        if (!(o instanceof Map<?, ?> m)) {
            return null;
        }
        InitiatorStamp s = new InitiatorStamp();
        s.initiatorId = str(m.get("initiatorId"));
        s.initiatorNode = str(m.get("initiatorNode"));
        s.requestId = str(m.get("requestId"));
        s.requestName = str(m.get("requestName"));
        s.serviceName = str(m.get("serviceName"));
        s.paramsDigest = str(m.get("paramsDigest"));
        s.issuedAt = m.get("issuedAt") instanceof Number n ? n.longValue() : parseLong(m.get("issuedAt"));
        s.signature = str(m.get("signature"));
        return s;
    }

    public String getInitiatorId() {
        return initiatorId;
    }

    public String getInitiatorNode() {
        return initiatorNode;
    }

    public String getRequestId() {
        return requestId;
    }

    public long getIssuedAt() {
        return issuedAt;
    }

    /** log 用：節點名稱＋EK 前 8 碼 */
    public String describe() {
        String ek = initiatorId == null ? "" : initiatorId.substring(0, Math.min(8, initiatorId.length()));
        return initiatorNode + " (" + ek + "…)";
    }

    private static String str(Object o) {
        return o == null ? "" : o.toString();
    }

    private static long parseLong(Object o) {
        try {
            return o == null ? 0 : Long.parseLong(o.toString());
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
