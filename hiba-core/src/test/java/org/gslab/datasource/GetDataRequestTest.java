package org.gslab.datasource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.HashMap;
import java.util.Map;
import org.json.JSONObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class GetDataRequestTest {

    static Map<String, Object> req(String json) {
        JSONObject o = new JSONObject(json);
        Map<String, Object> m = new HashMap<>();
        for (String k : o.keySet()) {
            m.put(k, o.get(k)); // 跟 HttpRequestHandler 一樣：巢狀物件是 JSONObject
        }
        GetDataRequest.normalize(m);
        return m;
    }

    @Test
    @DisplayName("params 物件轉成 JSON 文字（可序列化），解開後值不變")
    void normalize() {
        Map<String, Object> m = req("{\"source\":\"s\",\"query\":\"q\",\"params\":{\"id\":\"A-1\",\"n\":5}}");
        assertThat(m.get("params")).isInstanceOf(String.class);
        assertThat(GetDataRequest.problem(m)).isNull();
        assertThat(GetDataRequest.params(m.get("params"))).containsEntry("id", "A-1").containsEntry("n", 5);
        assertThat(GetDataRequest.problem(req("{\"source\":\"s\",\"query\":\"q\",\"params\":null}"))).isNull();
        assertThat(GetDataRequest.params(null)).isEmpty();
    }

    @Test
    @DisplayName("形狀錯誤：path 已停用、缺 source／query、params 不是物件或值是巢狀")
    void problems() {
        assertThat(GetDataRequest.problem(req("{\"source\":\"s\",\"path\":\"/api/x\"}"))).contains("removed in v2");
        assertThat(GetDataRequest.problem(req("{\"source\":\"s\",\"query\":\"q\",\"path\":\"/x\"}"))).contains("removed");
        assertThat(GetDataRequest.problem(req("{\"query\":\"q\"}"))).contains("source");
        assertThat(GetDataRequest.problem(req("{\"source\":\"s\"}"))).contains("query");
        assertThat(GetDataRequest.problem(req("{\"source\":\"s\",\"query\":\"q\",\"params\":[1]}"))).contains("object");
        assertThat(GetDataRequest.problem(req("{\"source\":\"s\",\"query\":\"q\",\"params\":{\"a\":{\"b\":1}}}")))
                .contains("single value");
        assertThatThrownBy(() -> GetDataRequest.params("not json")).hasMessageContaining("object");
    }
}
