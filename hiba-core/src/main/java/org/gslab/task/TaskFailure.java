package org.gslab.task;

import java.util.HashMap;
import java.util.Map;

/**
 * 任務失敗時的結果（代替節點的 TaskFinishMessage 內容）。欄位配合 {@code TaskResult.fromMap}（requestId 為字串）
 * 與各 Distributor 的 merge（{@code getFileDistributor} 看 transferred、error）。
 */
public final class TaskFailure {

    private TaskFailure() {}

    /**
     * @param flag 額外標記成 true 的欄位（例如 {@code timedOut}、{@code cancelled}、{@code authorizationRejected}），可為 null
     */
    public static Map<String, Object> of(
            String requestName, Object requestId, String serviceName, String nodeName, String reason, String flag) {
        Map<String, Object> r = new HashMap<>();
        if (requestName != null) {
            r.put("requestName", requestName);
        }
        if (requestId != null) {
            r.put("requestId", requestId.toString());
        }
        if (serviceName != null) {
            r.put("serviceName", serviceName);
        }
        r.put("nodeName", nodeName);
        r.put("success", false);
        r.put("state", false);
        r.put("transferred", false);
        if (flag != null) {
            r.put(flag, true);
        }
        r.put("errorMessage", reason);
        r.put("error", reason);
        return r;
    }
}
