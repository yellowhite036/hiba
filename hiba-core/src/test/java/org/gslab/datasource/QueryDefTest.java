package org.gslab.datasource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;
import org.json.JSONObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 具名查詢的設定解析與參數檢查（getData 第二版） */
class QueryDefTest {

    static QueryDef q(String json) {
        return QueryDef.parse("t", new JSONObject(json));
    }

    static void bad(String json, String msg) {
        assertThatThrownBy(() -> q(json)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining(msg);
    }

    @Test
    @DisplayName("解析：方法、路徑、查詢字串、參數、rows、fields（字串與值對應兩種寫法）")
    void parse() {
        QueryDef d = q("{\"path\":\"/api/items/{id}\",\"query\":{\"since\":\"{since}\",\"k\":\"v\"},"
                + "\"params\":{\"id\":{\"type\":\"string\",\"pattern\":\"^[A-Z0-9-]{1,20}$\"},"
                + "\"since\":{\"type\":\"date\",\"required\":false}},"
                + "\"rows\":\"$.data.items\",\"returns\":\"Item\","
                + "\"fields\":{\"itemId\":\"ID\",\"state\":{\"from\":\"ST\",\"map\":{\"10\":\"open\"}}}}");
        assertThat(d.method()).isEqualTo("GET");
        assertThat(d.query()).containsKeys("since", "k");
        assertThat(d.params()).containsOnlyKeys("id", "since");
        assertThat(d.rows()).isEqualTo("$.data.items");
        assertThat(d.returns()).isEqualTo("Item");
        assertThat(d.fields().get("itemId").from()).isEqualTo("ID");
        assertThat(d.fields().get("state").map()).containsEntry("10", "open");
        assertThat(d.disabled()).isFalse();
    }

    @Test
    @DisplayName("設定錯誤：路徑跳出、未宣告參數、路徑用選填參數、鍵裡放參數、GET 帶 body、壞型別")
    void invalid() {
        bad("{\"path\":\"api/x\"}", "path must start");
        bad("{\"path\":\"//evil/x\"}", "path must start");
        bad("{\"path\":\"/a/../b\"}", "..");
        bad("{\"path\":\"/a?x=1\"}", "path must start");
        bad("{\"path\":\"/a/{id}\"}", "undeclared parameter {id}");
        bad("{\"path\":\"/a/{id}\",\"params\":{\"id\":{\"type\":\"int\",\"required\":false}}}", "must be required");
        bad("{\"path\":\"/a\",\"query\":{\"x\":\"{y}\"}}", "undeclared parameter {y}");
        bad("{\"path\":\"/a\",\"query\":{\"{y}\":\"1\"},\"params\":{\"y\":{\"type\":\"int\"}}}", "query keys");
        bad("{\"path\":\"/a\",\"body\":{\"x\":1}}", "only for POST");
        bad("{\"method\":\"POST\",\"path\":\"/a\",\"body\":{\"{y}\":1},\"params\":{\"y\":{\"type\":\"int\"}}}", "body keys");
        bad("{\"method\":\"POST\",\"path\":\"/a\",\"body\":{\"x\":\"{z}\"}}", "undeclared parameter {z}");
        bad("{\"method\":\"DELETE\",\"path\":\"/a\"}", "GET or POST");
        bad("{\"path\":\"/a\",\"rows\":\"data.items\"}", "rows");
        bad("{\"path\":\"/a\",\"params\":{\"s\":{\"type\":\"string\"}}}", "pattern");
        bad("{\"path\":\"/a\",\"params\":{\"s\":{\"type\":\"enum\"}}}", "values");
        bad("{\"path\":\"/a\",\"params\":{\"s\":{\"type\":\"blob\"}}}", "type must be");
        bad("{\"path\":\"/a\",\"params\":{\"s\":{\"type\":\"string\",\"pattern\":\"[\"}}}", "bad pattern");
        assertThatThrownBy(() -> QueryDef.parse("bad name", new JSONObject("{\"path\":\"/a\"}")))
                .hasMessageContaining("query name");
    }

    @Test
    @DisplayName("參數：未宣告的拒絕、必填不能少、選填可省略；型別與範圍都檢查")
    void params() {
        QueryDef d = q("{\"path\":\"/a\",\"params\":{"
                + "\"id\":{\"type\":\"string\",\"pattern\":\"^[A-Z]{2}-[0-9]{3}$\"},"
                + "\"n\":{\"type\":\"int\",\"min\":1,\"max\":500,\"required\":false},"
                + "\"day\":{\"type\":\"date\",\"required\":false},"
                + "\"at\":{\"type\":\"datetime\",\"required\":false},"
                + "\"st\":{\"type\":\"enum\",\"values\":[\"open\",\"closed\"],\"required\":false}}}");
        Map<String, Object> ok = d.checkParams(Map.of("id", "AB-123", "n", 5, "day", "2026-12-17",
                "at", "2026-12-17T10:00:00+08:00", "st", "open"));
        assertThat(ok).containsEntry("id", "AB-123").containsEntry("n", 5L).containsEntry("st", "open");
        assertThat(d.checkParams(Map.of("id", "AB-123"))).containsOnlyKeys("id");
        assertThat(d.checkParams(Map.of("id", "AB-123", "n", "7"))).containsEntry("n", 7L);
        assertThat(d.checkParams(Map.of("id", "AB-123", "n", new BigDecimal("8")))).containsEntry("n", 8L);
        Map<String, Object> withNull = new HashMap<>(Map.of("id", "AB-123"));
        withNull.put("n", JSONObject.NULL);
        assertThat(d.checkParams(withNull)).containsOnlyKeys("id");

        assertThatThrownBy(() -> d.checkParams(Map.of())).hasMessageContaining("needs parameter id");
        assertThatThrownBy(() -> d.checkParams(Map.of("id", "AB-123", "x", 1))).hasMessageContaining("has no parameter(s) [x]");
        assertThatThrownBy(() -> d.checkParams(Map.of("id", "AB-123' OR 1=1 --"))).hasMessageContaining("does not match");
        assertThatThrownBy(() -> d.checkParams(Map.of("id", "AB-123", "n", 501))).hasMessageContaining("between");
        assertThatThrownBy(() -> d.checkParams(Map.of("id", "AB-123", "n", 1.5))).hasMessageContaining("integer");
        assertThatThrownBy(() -> d.checkParams(Map.of("id", "AB-123", "n", "1e3"))).hasMessageContaining("integer");
        assertThatThrownBy(() -> d.checkParams(Map.of("id", "AB-123", "day", "2026-13-01"))).hasMessageContaining("date");
        assertThatThrownBy(() -> d.checkParams(Map.of("id", "AB-123", "at", "yesterday"))).hasMessageContaining("ISO 8601");
        assertThatThrownBy(() -> d.checkParams(Map.of("id", "AB-123", "st", "deleted"))).hasMessageContaining("one of");
        assertThatThrownBy(() -> d.checkParams(Map.of("id", "x".repeat(200)))).hasMessageContaining("longer than");
        assertThatThrownBy(() -> d.checkParams(Map.of("id", true))).hasMessageContaining("does not match");
    }

    @Test
    @DisplayName("maxLength：只有寫了的文字參數放寬，超過或寫錯都拒絕")
    void maxLength() {
        QueryDef d = q("{\"path\":\"/a\",\"method\":\"POST\",\"body\":{\"s\":\"{s}\",\"t\":\"{t}\"},\"params\":{"
                + "\"s\":{\"type\":\"string\",\"pattern\":\"x+\",\"maxLength\":3000},"
                + "\"t\":{\"type\":\"string\",\"pattern\":\"x+\",\"required\":false}}}");
        assertThat(d.checkParams(Map.of("s", "x".repeat(3000)))).containsOnlyKeys("s");
        assertThatThrownBy(() -> d.checkParams(Map.of("s", "x".repeat(3001)))).hasMessageContaining("longer than 3000");
        assertThatThrownBy(() -> d.checkParams(Map.of("s", "x", "t", "x".repeat(129)))).hasMessageContaining("longer than 128");
        for (String m : new String[] {"0", "-1", "4001"}) {
            bad("{\"path\":\"/a\",\"params\":{\"s\":{\"type\":\"string\",\"pattern\":\"x\",\"maxLength\":" + m + "}}}", "maxLength");
        }
        bad("{\"path\":\"/a\",\"params\":{\"n\":{\"type\":\"int\",\"maxLength\":10}}}", "maxLength");
    }

    @Test
    @DisplayName("不收參數的查詢：帶任何參數都拒絕")
    void noParams() {
        QueryDef d = q("{\"path\":\"/a\"}");
        assertThat(d.checkParams(null)).isEmpty();
        assertThatThrownBy(() -> d.checkParams(Map.of("x", 1))).hasMessageContaining("takes none");
    }
}
