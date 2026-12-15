package org.gslab.authorization;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.json.JSONObject;

/**
 * 拒絕聲明：Validator 不簽某個授權請求時，用自己的 TPM 簽「我在這個時間、因為這個理由拒絕了這個請求」。
 *
 * <p>以前拒簽理由只是轉送節點附上的一行文字，broker 或中間節點可以捏造或隱瞞。現在拒絕聲明沿轉送路徑
 * （或 HTTP 403 回應）原樣回到 broker，broker 用鏈上公鑰驗證後記在任務紀錄（{@code /api/tasks}），
 * 任何人都能用同樣的方式重新驗證。只有提出者的 TPM 簽章正確的請求才會簽拒絕聲明，
 * 避免未登記的人送大量請求讓 Validator 的 TPM 一直簽。</p>
 */
public final class Refusal {

    public static final String FORMAT = "HIBA-REFUSAL-V1";
    static final int MAX_REASON = 300;

    String certificateId;
    String requestId;
    String serviceName;
    String targetNode;
    String taskDigest;
    String validatorId;
    String validatorNode;
    String check;
    String reason;
    long at;
    String signature = "";

    public byte[] signingPayload() {
        return String.join(
                        "\n",
                        FORMAT,
                        certificateId,
                        requestId,
                        serviceName,
                        targetNode,
                        taskDigest,
                        validatorId,
                        validatorNode,
                        check,
                        reason,
                        Long.toString(at))
                .getBytes(StandardCharsets.UTF_8);
    }

    static Refusal create(
            AuthorizationCertificate cert,
            String validatorId,
            String validatorNode,
            Decision d,
            long now,
            InitiatorStamp.Signer signer)
            throws Exception {
        Refusal r = new Refusal();
        r.certificateId = str(cert.certificateId);
        r.requestId = str(cert.requestId);
        r.serviceName = str(cert.serviceName);
        r.targetNode = str(cert.targetNode);
        r.taskDigest = str(cert.taskDigest);
        r.validatorId = str(validatorId);
        r.validatorNode = str(validatorNode);
        r.check = clean(d.check(), 40);
        r.reason = clean(d.reason(), MAX_REASON);
        r.at = now;
        r.signature = Base64.getEncoder().encodeToString(signer.sign(r.signingPayload()));
        return r;
    }

    public JSONObject toJson() {
        return new JSONObject()
                .put("format", FORMAT)
                .put("certificateId", certificateId)
                .put("requestId", requestId)
                .put("serviceName", serviceName)
                .put("targetNode", targetNode)
                .put("taskDigest", taskDigest)
                .put("validatorId", validatorId)
                .put("validatorNode", validatorNode)
                .put("check", check)
                .put("reason", reason)
                .put("at", at)
                .put("signature", signature);
    }

    /** @throws IllegalArgumentException 格式不對 */
    public static Refusal fromJson(JSONObject j) {
        if (!FORMAT.equals(j.optString("format"))) {
            throw new IllegalArgumentException("not a " + FORMAT + " statement");
        }
        Refusal r = new Refusal();
        r.certificateId = j.getString("certificateId");
        r.requestId = j.getString("requestId");
        r.serviceName = j.getString("serviceName");
        r.targetNode = j.getString("targetNode");
        r.taskDigest = j.getString("taskDigest");
        r.validatorId = j.getString("validatorId");
        r.validatorNode = j.getString("validatorNode");
        r.check = j.getString("check");
        r.reason = j.getString("reason");
        r.at = j.getLong("at");
        r.signature = j.getString("signature");
        if (!r.reason.equals(clean(r.reason, MAX_REASON)) || !r.check.equals(clean(r.check, 40))) {
            throw new IllegalArgumentException("malformed refusal text");
        }
        return r;
    }

    public String validatorId() {
        return validatorId;
    }

    public String validatorNode() {
        return validatorNode;
    }

    public String check() {
        return check;
    }

    public String reason() {
        return reason;
    }

    /** 給人看的一行 */
    public String describe() {
        return validatorNode + " (" + check + "): " + reason;
    }

    /** 換行會讓簽章內容的欄位錯位，一律換成空白；過長的截斷 */
    static String clean(String s, int max) {
        String t = str(s).replace('\r', ' ').replace('\n', ' ');
        return t.length() > max ? t.substring(0, max) : t;
    }

    private static String str(Object o) {
        return o == null ? "" : o.toString();
    }
}
