package org.gslab.model;

import java.util.Map;

/**
 * 「連得到 broker，但沒有節點有這個檔案／資料」的說明，和「連不到 broker」分開。
 *
 * <p>broker 拒絕登記時，RegisteResponse 只有一個文字欄位（handleBrokerHost）：成功時是 broker 的位址，
 * 失敗時本來就會放原因（例如 "Broker queue is full"），並一層層原樣傳回請求節點。這裡沿用那個欄位放
 * {@link #brokerReason}；不改 RegisteResponse 本身，新舊版節點才能互通。</p>
 */
public final class NoResource {

    static final String MARK = "No node in reach has this resource";

    private NoResource() {}

    /** 最上層 broker 回給下層的原因 */
    public static String brokerReason(String brokerHost) {
        return MARK + " (asked broker " + brokerHost + ")";
    }

    /** 請求節點：broker 拒絕登記時要給使用者的訊息 */
    public static String registrationError(String brokerInfo, Map<String, Object> request) {
        return brokerInfo != null && brokerInfo.startsWith(MARK)
                ? message(request)
                : "Registration with broker failed. Broker info: " + brokerInfo;
    }

    /** 沒有上層 broker、這一層也處理不了：自己是最上層 broker 就是找不到；否則是還沒連上 broker */
    public static String noUpstreamError(boolean isBroker, Map<String, Object> request) {
        return isBroker ? message(request) : "This node is not connected to a broker yet; try again in a minute";
    }

    /** 找不到什麼。開頭固定，錯誤代碼和網頁依它判斷 */
    static String message(Map<String, Object> request) {
        Object service = request.get("serviceName");
        if ("getFile".equals(service)) {
            return "File not found: no online node shares " + request.get("fileName");
        }
        if ("getData".equals(service)) {
            return "No node in reach provides " + request.get("source") + "/" + request.get("query");
        }
        return "No node in reach can handle " + service;
    }
}
