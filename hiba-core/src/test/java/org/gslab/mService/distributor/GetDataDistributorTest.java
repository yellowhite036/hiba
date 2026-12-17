package org.gslab.mService.distributor;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.gslab.datasource.DataRecord;
import org.gslab.datasource.DataSourceConfig;
import org.gslab.model.RequestId;
import org.gslab.model.TaskAssignment;
import org.json.JSONObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class GetDataDistributorTest {

    static final DataSourceConfig NONE = DataSourceConfig.empty();
    static final DataSourceConfig HAS_QMS = DataSourceConfig.parse(
            new JSONObject("{\"DataSources\":{\"qms\":{\"url\":\"http://127.0.0.1:8300\","
                    + "\"queries\":{\"machines\":{\"path\":\"/api/view/machines\"}}}}}"));

    static getDataDistributor distributor(DataSourceConfig local, String source) {
        getDataDistributor d = new getDataDistributor(local);
        Map<String, Object> w = new HashMap<>();
        w.put("requestId", RequestId.generate());
        w.put("requestName", "r1");
        w.put("serviceName", "getData");
        w.put("nodeName", "NewNode-205");
        w.put("source", source);
        w.put("query", "machines");
        w.put("params", "{\"line\":\"A\"}");
        d.setWorkInformation(w);
        return d;
    }

    /** 資源公告：每個來源都有 machines 查詢（「來源/查詢」） */
    static Map<String, Object> res(String... sources) {
        return new HashMap<>(Map.of("dataSource", java.util.Arrays.stream(sources).map(s -> s + "/machines").toList()));
    }

    @Test
    @DisplayName("只派給第一台有這個「來源/查詢」的節點，不派給請求節點，source/query/params 帶在任務裡")
    void assignsOneNode() {
        getDataDistributor d = distributor(NONE, "scada");
        assertThat(d.mappingTask("NewNode-205", res("scada"), null, Map.of())).isNull(); // 請求節點自己
        assertThat(d.mappingTask("NewNode-141", res("erp"), null, Map.of())).isNull();
        assertThat(d.mappingTask("NewNode-173", new HashMap<>(Map.of("dataSource", List.of("scada/other"))), null, Map.of()))
                .isNull(); // 有這個來源、但沒有這個查詢
        TaskAssignment a = d.mappingTask("NewNode-11", res("mes", "scada"), null, Map.of()); // 下層 broker（含 12）
        assertThat(a).isNotNull();
        assertThat(a.getNodeName()).isEqualTo("NewNode-11");
        Map<String, Object> m = a.toMap();
        assertThat(m).containsEntry("source", "scada").containsEntry("query", "machines")
                .containsEntry("params", "{\"line\":\"A\"}");
        assertThat(d.mappingTask("NewNode-12", res("scada"), null, Map.of())).isNull(); // 已派出
        assertThat(d.mappingLocalTask(Map.of(), Map.of())).isNull();

        // 任務經過 TaskStartMessage → 執行節點的 TaskAssignment.fromMap 後，source/query/params 還在
        assertThat(TaskAssignment.fromMap(m).toMap()).containsEntry("source", "scada").containsEntry("query", "machines")
                .containsEntry("params", "{\"line\":\"A\"}");
    }

    @Test
    @DisplayName("broker 自己有這個來源：不派給子節點，在本機讀")
    void localFirst() {
        getDataDistributor d = distributor(HAS_QMS, "qms");
        assertThat(d.mappingTask("NewNode-141", res("qms"), null, Map.of())).isNull();
        TaskAssignment a = d.mappingLocalTask(Map.of(), Map.of());
        assertThat(a).isNotNull();
        assertThat(a.toMap()).containsEntry("source", "qms");
        assertThat(d.mappingLocalTask(Map.of(), Map.of())).isNull();
    }

    @Test
    @DisplayName("合併：執行節點與下層 broker 的結果都能取出資料；失敗時帶回各節點原因")
    void results() throws Exception {
        Map<String, Object> rec = new HashMap<>();
        rec.put("bodyGzip", DataRecord.gzip("{}".getBytes()));
        rec.put("sha256", DataRecord.sha256Hex("{}".getBytes()));

        getDataDistributor viaSubBroker = distributor(NONE, "scada");
        Map<String, Object> sub = new HashMap<>(Map.of("success", true, "state", true,
                "result", new HashMap<>(Map.of("success", true, "data", rec))));
        viaSubBroker.merge(new LinkedHashMap<>(Map.of("NewNode-11", sub)));
        Map<String, Object> out = viaSubBroker.getResult(null, null, null);
        assertThat(out).containsEntry("success", true);
        @SuppressWarnings("unchecked")
        Map<String, Object> inner = (Map<String, Object>) out.get("result");
        assertThat(inner).containsEntry("success", true).containsEntry("source", "scada");
        assertThat(DataRecord.find(inner)).isSameAs(rec);

        getDataDistributor failed = distributor(NONE, "scada");
        failed.merge(new LinkedHashMap<>(Map.of("NewNode-11", new HashMap<>(Map.of("success", false,
                "result", new HashMap<>(Map.of("success", false, "errorMessage", "NewNode-12: cannot connect")))))));
        Map<String, Object> f = failed.getResult(null, null, null);
        assertThat(f).containsEntry("success", false);
        assertThat(f.get("errorMessage").toString()).contains("NewNode-11: NewNode-12: cannot connect");

        // 中間 broker 轉送上層的結果：上層結果放在 workInformation（沒有 merge），要原樣帶下去
        getDataDistributor relay = new getDataDistributor(NONE);
        relay.setWorkInformation(new HashMap<>(Map.of("requestId", RequestId.generate(), "source", "erp",
                "query", "summary", "success", true, "data", rec)));
        Map<String, Object> relayed = relay.getResult(null, null, null);
        assertThat(relayed).containsEntry("success", true);
        assertThat(DataRecord.find(relayed)).isSameAs(rec);

        getDataDistributor relayFail = new getDataDistributor(NONE);
        relayFail.setWorkInformation(new HashMap<>(Map.of("requestId", RequestId.generate(), "source", "erp",
                "success", false, "errorMessage", "NewNode-141: cannot connect")));
        assertThat(relayFail.getResult(null, null, null).get("errorMessage")).isEqualTo("NewNode-141: cannot connect");

        getDataDistributor nobody = distributor(NONE, "plm");
        assertThat(nobody.getResult(null, null, null).get("errorMessage").toString())
                .contains("No node in reach provides data source plm with query machines");
    }
}
