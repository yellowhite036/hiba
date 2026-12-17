package org.gslab.datasource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 結果整理：rows 找資料列、fields 改欄位名稱與值；程式不認識任何系統，全看設定 */
class ResultShaperTest {

    static HttpDataConnector.Fetch fetch(String ct, String body) {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        return new HttpDataConnector.Fetch(200, ct, b, DataRecord.sha256Hex(b), 1);
    }

    static QueryDef q(String extra) {
        return QueryDef.parse("t", new JSONObject("{\"path\":\"/a\"" + extra + "}"));
    }

    @Test
    @DisplayName("沒寫 rows/fields：原樣回傳；JSON 陣列算筆數")
    void passThrough() throws Exception {
        ResultShaper.Shaped s = ResultShaper.shape(q(""), fetch("application/json", "[1,2,3]"));
        assertThat(new String(s.body(), StandardCharsets.UTF_8)).isEqualTo("[1,2,3]");
        assertThat(s.rows()).isEqualTo(3);
        ResultShaper.Shaped csv = ResultShaper.shape(q(""), fetch("text/csv", "a,b\n1,2"));
        assertThat(csv.rows()).isNull();
        assertThat(csv.contentType()).isEqualTo("text/csv");
    }

    @Test
    @DisplayName("rows 找到巢狀的資料列；fields 只留列出的欄位、改名、支援點號與值對應，對不上的值原樣保留並計數")
    void shape() throws Exception {
        String body = "{\"data\":{\"items\":["
                + "{\"ID\":\"X1\",\"ST\":\"10\",\"secret\":\"s\",\"cust\":{\"name\":\"甲\"}},"
                + "{\"ID\":\"X2\",\"ST\":\"99\"}]}}";
        QueryDef def = q(",\"rows\":\"$.data.items\",\"fields\":{\"itemId\":\"ID\","
                + "\"state\":{\"from\":\"ST\",\"map\":{\"10\":\"open\"}},\"customer\":\"cust.name\"}");
        ResultShaper.Shaped s = ResultShaper.shape(def, fetch("application/json", body));
        JSONArray a = new JSONArray(new String(s.body(), StandardCharsets.UTF_8));
        assertThat(s.rows()).isEqualTo(2);
        assertThat(s.unmappedValues()).isEqualTo(1);
        assertThat(a.getJSONObject(0).toMap()).isEqualTo(Map.of("itemId", "X1", "state", "open", "customer", "甲"));
        assertThat(a.getJSONObject(1).toMap()).isEqualTo(Map.of("itemId", "X2", "state", "99"));
        assertThat(s.contentType()).startsWith("application/json");
    }

    @Test
    @DisplayName("rows 指到物件：回傳單一物件；rows 不存在或回應不是 JSON：錯誤")
    void edges() throws Exception {
        ResultShaper.Shaped one = ResultShaper.shape(q(",\"rows\":\"$.item\",\"fields\":{\"k\":\"K\"}"),
                fetch("application/json", "{\"item\":{\"K\":1,\"Z\":2}}"));
        assertThat(new JSONObject(new String(one.body(), StandardCharsets.UTF_8)).toMap()).isEqualTo(Map.of("k", 1));
        assertThat(one.rows()).isNull();
        assertThatThrownBy(() -> ResultShaper.shape(q(",\"rows\":\"$.nope\""), fetch("application/json", "{}")))
                .hasMessageContaining("not in the response");
        assertThatThrownBy(() -> ResultShaper.shape(q(",\"fields\":{\"a\":\"b\"}"), fetch("text/csv", "a,b")))
                .hasMessageContaining("not a JSON object or array");
    }
}
