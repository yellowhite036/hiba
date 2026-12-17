package org.gslab.mService.distributor;

import io.netty.channel.Channel;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import org.gslab.Distributor;
import org.gslab.configuration.ServiceConfiguration;
import org.gslab.datasource.DataRecord;
import org.gslab.datasource.DataSourceConfig;
import org.gslab.mService.taker.getDataTaker;
import org.gslab.model.RequestId;
import org.gslab.model.TaskAssignment;
import org.gslab.model.TaskRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * getData：把具名查詢派給擁有該「來源/查詢」的節點（只派一台）。broker 自己就有時在本機讀；
 * 在下層 broker 底下時派給那台下層 broker，由它再往下派。結果原路帶回請求節點。
 */
public class getDataDistributor extends Distributor {

    private static final Logger logger = LoggerFactory.getLogger(getDataDistributor.class);

    private final Map<String, Map<String, Object>> results = new LinkedHashMap<>();
    private boolean assigned;
    private final DataSourceConfig local;

    public getDataDistributor() {
        this((DataSourceConfig) null);
    }

    public getDataDistributor(ServiceConfiguration config) {
        this((DataSourceConfig) null);
    }

    /** local 為 null 時用這個節點的 env.json 設定 */
    getDataDistributor(DataSourceConfig local) {
        this.local = local;
    }

    private DataSourceConfig local() {
        return local != null ? local : DataSourceConfig.get();
    }

    @Override
    public Distributor getNewInstance() {
        return new getDataDistributor(local);
    }

    private String param(String key) {
        Map<String, Object> w = getWorkInformation();
        return w != null && w.get(key) instanceof String s ? s : null;
    }

    @Override
    public TaskAssignment mappingTask(
            String nodeName, Map<String, Object> resource, Channel networkChannel, Map<String, Object> resourceInThisTier) {
        String source = param("source");
        String query = param("query");
        if (source == null || query == null || assigned || local().hasQuery(source, query)) {
            return null; // 沒指定、已派出，或 broker 自己有（由 mappingLocalTask 在本機讀）
        }
        if (nodeName.equals(param("nodeName")) || !getDataTaker.hasQuery(resource, source, query)) {
            return null;
        }
        assigned = true;
        logger.atInfo().log("[getData] {}/{} assigned to {}", source, query, nodeName);
        return assignment(nodeName, source);
    }

    @Override
    public TaskAssignment mappingLocalTask(Map<String, Object> localResource, Map<String, Object> resourceInThisTier) {
        String source = param("source");
        String query = param("query");
        if (source == null || query == null || assigned || !local().hasQuery(source, query)) {
            return null;
        }
        assigned = true;
        logger.atInfo().log("[getData] {}/{} read on this broker", source, query);
        return assignment("localhost", source);
    }

    private TaskAssignment assignment(String nodeName, String source) {
        TaskRequest req = getTaskRequest();
        TaskAssignment a = new TaskAssignment();
        if (req != null) {
            a.setRequestName(req.getRequestName());
            a.setServiceName(req.getServiceName());
        }
        a.setNodeName(nodeName);
        a.setDistributeFinish(false);
        a.addTaskData("source", source);
        a.addTaskData("query", param("query"));
        if (param("params") != null) {
            a.addTaskData("params", param("params"));
        }
        return a;
    }

    @Override
    public Map<String, Object> mapping(
            String name, Map<String, Object> resource, Channel networkChannel, Map<String, Object> resourceInThisTier) {
        TaskAssignment a = mappingTask(name, resource, networkChannel, resourceInThisTier);
        return a != null ? a.toMap() : null;
    }

    @Override
    public Map<String, Object> mappingLocal(Map<String, Object> localResource, Map<String, Object> resourceInThisTier) {
        TaskAssignment a = mappingLocalTask(localResource, resourceInThisTier);
        return a != null ? a.toMap() : null;
    }

    @Override
    public void merge(Map<String, Map<String, Object>> allResult) {
        results.putAll(allResult);
    }

    @Override
    public Map<String, Object> getResult(Channel brokerChannel, Channel requestNodeChannel, Integer lowerBrokerPort) {
        Map<String, Object> inner = new HashMap<>();
        inner.put("serviceName", "getData");
        inner.put("status", "completed");
        inner.put("timestamp", System.currentTimeMillis());
        TaskRequest req = getTaskRequest();
        RequestId requestId = req != null ? req.getRequestId() : null;
        if (requestId == null && getWorkInformation() != null && getWorkInformation().get("requestId") instanceof RequestId r) {
            requestId = r;
        }
        inner.put("requestId", requestId != null ? requestId : RequestId.UNKNOWN);
        if (req != null) {
            inner.put("requestTimeStamp", req.getRequestTimeStamp());
        }
        inner.put("source", param("source"));
        inner.put("query", param("query"));

        // 這台只是把上層 broker 的結果轉給下面的請求者時（handleBrokerRouteAndFinish），上層的結果放在 workInformation，
        // 沒有經過 merge：要從那裡取，不能當成「沒有節點有這個來源」
        Map<String, Object> w = getWorkInformation();
        Map<String, Object> data = w == null ? null : DataRecord.find(w);
        String upstreamError = data == null && w != null && Boolean.FALSE.equals(w.get("success"))
                ? DataRecord.findError(w)
                : null;
        StringBuilder errors = new StringBuilder(upstreamError == null ? "" : upstreamError);
        for (Map.Entry<String, Map<String, Object>> e : data != null ? Map.<String, Map<String, Object>>of().entrySet()
                : results.entrySet()) {
            Map<String, Object> rec = DataRecord.find(e.getValue());
            if (rec != null && !Boolean.FALSE.equals(e.getValue().get("success"))) {
                data = rec;
                break;
            }
            String err = DataRecord.findError(e.getValue());
            if (err != null) {
                errors.append(errors.length() > 0 ? "; " : "").append(e.getKey()).append(": ").append(err);
            }
        }
        Map<String, Object> out = new HashMap<>();
        if (data != null) {
            inner.put("data", data);
            inner.put("success", true);
            inner.put("state", true);
            out.put("success", true);
        } else {
            String msg = errors.length() > 0 ? errors.toString()
                    : "No node in reach provides data source " + param("source") + " with query " + param("query");
            inner.put("success", false);
            inner.put("state", false);
            inner.put("errorMessage", msg);
            inner.put("error", msg);
            out.put("success", false);
            out.put("errorMessage", msg);
        }
        out.put("result", inner);
        return out;
    }

    @Override
    public void handleTaskFail(String name, Map<String, Object> resource, Map<String, Object> task) {
        logger.atWarn().log("[getData] node {} failed or disconnected while reading {}", name, param("source"));
    }

    @Override
    public boolean hasMoreRound() {
        return false;
    }
}
