package org.gslab.admin;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.util.Map;
import java.util.TreeMap;
import org.json.JSONObject;

/**
 * 一個管理指令（第一版）。操作者用自己節點的 TPM 簽 {@link #payload()}；目標節點用鏈上公鑰驗證。
 *
 * <ul>
 * <li>{@code target}：目標節點的 EK（可只寫前段，至少 16 字），或 {@code *}＝所有節點（只限唯讀操作）。</li>
 * <li>{@code commandId} 每次不同，目標節點記住用過的 id，同一個指令不會被執行第二次。</li>
 * <li>{@code expiresAt} 之後無效；有效期最長 {@link AdminService#MAX_TTL_MS}。</li>
 * </ul>
 */
public final class AdminCommand {

    static final String PREFIX = "HIBA-ADMIN-V1";

    final String commandId;
    final String operatorEk;
    final String target;
    final String op;
    final TreeMap<String, String> args;
    final long issuedAt;
    final long expiresAt;
    final String signature;

    AdminCommand(
            String commandId,
            String operatorEk,
            String target,
            String op,
            Map<String, String> args,
            long issuedAt,
            long expiresAt,
            String signature) {
        this.commandId = commandId;
        this.operatorEk = operatorEk;
        this.target = target;
        this.op = op;
        this.args = new TreeMap<>(args == null ? Map.of() : args);
        this.issuedAt = issuedAt;
        this.expiresAt = expiresAt;
        this.signature = signature;
    }

    AdminCommand withSignature(String sig) {
        return new AdminCommand(commandId, operatorEk, target, op, args, issuedAt, expiresAt, sig);
    }

    /** 操作者簽的內容：除了簽章以外的全部欄位，參數依鍵排序 */
    byte[] payload() {
        StringBuilder sb = new StringBuilder();
        sb.append(PREFIX).append('\n')
                .append(nz(commandId)).append('\n')
                .append(nz(operatorEk)).append('\n')
                .append(nz(target)).append('\n')
                .append(nz(op)).append('\n')
                .append(issuedAt).append('\n')
                .append(expiresAt);
        for (Map.Entry<String, String> e : args.entrySet()) {
            sb.append('\n').append(escape(e.getKey())).append('=').append(escape(e.getValue()));
        }
        return sb.toString().getBytes(UTF_8);
    }

    String toJson() {
        JSONObject o = new JSONObject();
        o.put("commandId", commandId);
        o.put("operatorEk", operatorEk);
        o.put("target", target);
        o.put("op", op);
        o.put("args", new JSONObject(args));
        o.put("issuedAt", issuedAt);
        o.put("expiresAt", expiresAt);
        o.put("signature", signature == null ? "" : signature);
        return o.toString();
    }

    static AdminCommand fromJson(String json) {
        JSONObject o = new JSONObject(json);
        Map<String, String> args = new TreeMap<>();
        JSONObject a = o.optJSONObject("args");
        if (a != null) {
            for (String k : a.keySet()) {
                args.put(k, a.optString(k, ""));
            }
        }
        return new AdminCommand(
                o.optString("commandId", ""),
                o.optString("operatorEk", ""),
                o.optString("target", ""),
                o.optString("op", ""),
                args,
                o.optLong("issuedAt", 0),
                o.optLong("expiresAt", 0),
                o.optString("signature", ""));
    }

    boolean isBroadcast() {
        return "*".equals(target);
    }

    String arg(String key, String def) {
        String v = args.get(key);
        return v == null || v.isEmpty() ? def : v;
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    /** 參數裡的換行、等號、反斜線跳脫，簽章內容才不會有兩種解讀 */
    private static String escape(String s) {
        return nz(s).replace("\\", "\\\\").replace("\n", "\\n").replace("=", "\\=");
    }
}
