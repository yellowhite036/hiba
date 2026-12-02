package org.gslab.message_hiba;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;

public class GetBrokerListResponse extends Message {

    /**
     * 固定為加上 brokerEks 之前自動算出的值：新舊版本可以互相讀（舊版忽略 brokerEks，新版讀舊版時 brokerEks 為 null）。
     */
    private static final long serialVersionUID = -8821368594654994162L;

    private final ArrayList<String> brokerList;
    /** broker 位址 → EK（C2）。下層 broker 連到清單上的位址時，對方必須是這個 EK */
    private final HashMap<String, String> brokerEks;

    public GetBrokerListResponse(ArrayList<String> brokerList) {
        this(brokerList, null);
    }

    public GetBrokerListResponse(ArrayList<String> brokerList, Map<String, String> brokerEks) {
        this.brokerList = brokerList;
        this.brokerEks = brokerEks == null ? new HashMap<>() : new HashMap<>(brokerEks);
    }

    public ArrayList<String> getBrokerList() {
        return brokerList;
    }

    /** 舊版 accounting server 送來的沒有這一項，回傳空的 */
    public Map<String, String> getBrokerEks() {
        return brokerEks == null ? Map.of() : brokerEks;
    }
}
