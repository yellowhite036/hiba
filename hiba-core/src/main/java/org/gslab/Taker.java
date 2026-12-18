package org.gslab;

import java.util.Map;

public abstract class Taker {

    private Map<String, Object> requestInformation;

    public Taker() {}

    public void setRequestInformation(Map<String, Object> requestInformation) {
        this.requestInformation = requestInformation;
    }

    public Map<String, Object> getRequestInformation() {
        return requestInformation;
    }

    public Taker getNewInstance() {
        return this;
    }

    public abstract boolean checkCanHandleRequest(boolean hasBroker, Map<String, Object> resourceInThisTier);

    /**
     * 這台是 broker、自己發起的請求「這一層能處理」時才會問：資源不在這台本身、要交給分派流程派給下層節點嗎？
     * 回 true 時，請求會像別台送來的一樣進這台的請求佇列（收集授權、派送、合併結果），不會直接在本機執行。
     *
     * <p>預設 false（維持直接在本機執行）：有些服務在 broker 上本來就只該在這台做（例如 NTP、InitializeDevice）。
     * 依資源決定由哪台執行的服務（例如 getData）要覆寫。這個方法不能有副作用。
     *
     * @param localResource 只有這台本身的資源（不含下層節點）
     */
    public boolean needsDispatch(Map<String, Object> localResource) {
        return false;
    }
}
