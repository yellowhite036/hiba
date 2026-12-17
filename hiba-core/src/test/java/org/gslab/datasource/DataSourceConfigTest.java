package org.gslab.datasource;

import static org.assertj.core.api.Assertions.assertThat;

import org.json.JSONObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class DataSourceConfigTest {

    static final String Q = "\"queries\":{\"items.all\":{\"path\":\"/api/items\"}}";

    private static DataSourceConfig parse(String dataSources) {
        return DataSourceConfig.parse(new JSONObject("{\"DataSources\":" + dataSources + "}"));
    }

    @Test
    @DisplayName("合法設定：預設值、網址結尾的 / 去掉、註解欄位略過、查詢名稱")
    void validAndDefaults() {
        DataSourceConfig c = parse("{\"//\":\"x\","
                + "\"a\":{\"url\":\"http://127.0.0.1:8300/\"," + Q + "},"
                + "\"b\":{\"type\":\"HTTP\",\"url\":\"http://localhost:8300\",\"timeoutMs\":5,\"maxBytes\":999999999,"
                + "\"queries\":{\"//\":\"c\",\"x\":{\"path\":\"/x\"},\"y\":{\"path\":\"/y\",\"disabled\":true}}}}");
        assertThat(c.names()).containsExactly("a", "b");
        DataSourceConfig.Source a = c.source("a").orElseThrow();
        assertThat(a.baseUrl().toString()).isEqualTo("http://127.0.0.1:8300");
        assertThat(a.queries()).containsOnlyKeys("items.all");
        assertThat(a.timeoutMs()).isEqualTo(DataSourceConfig.DEFAULT_TIMEOUT_MS);
        DataSourceConfig.Source b = c.source("b").orElseThrow();
        assertThat(b.timeoutMs()).isEqualTo(1_000); // 夾在 1–60 秒
        assertThat(b.maxBytes()).isEqualTo(16 * 1024 * 1024);
        assertThat(c.has("a")).isTrue();
        assertThat(c.has("z")).isFalse();
        assertThat(c.has(null)).isFalse();
    }

    @Test
    @DisplayName("公告的資源是「來源/查詢」，停用的查詢不公告、也不算有")
    void resources() {
        DataSourceConfig c = parse("{\"a\":{\"url\":\"http://127.0.0.1:1\"," + Q + "},"
                + "\"b\":{\"url\":\"http://127.0.0.1:2\",\"queries\":{\"x\":{\"path\":\"/x\"},\"y\":{\"path\":\"/y\",\"disabled\":true}}}}");
        assertThat(c.resources()).containsExactly("a/items.all", "b/x");
        assertThat(c.hasQuery("b", "x")).isTrue();
        assertThat(c.hasQuery("b", "y")).isFalse();
        assertThat(c.hasQuery("b", "nope")).isFalse();
        assertThat(c.hasQuery("nope", "x")).isFalse();
    }

    @Test
    @DisplayName("沒有 queries 的來源不接受（第一版的 allow 已移除）；壞掉的查詢略過，其他照用")
    void queriesRequired() {
        assertThat(parse("{\"a\":{\"url\":\"http://127.0.0.1:1\",\"allow\":[\"/api/\"]}}").names()).isEmpty();
        assertThat(parse("{\"a\":{\"url\":\"http://127.0.0.1:1\",\"queries\":{}}}").names()).isEmpty();
        DataSourceConfig c = parse("{\"a\":{\"url\":\"http://127.0.0.1:1\",\"allow\":[\"/api/\"],"
                + "\"queries\":{\"ok\":{\"path\":\"/ok\"},\"bad\":{\"path\":\"../x\"}}}}");
        assertThat(c.source("a").orElseThrow().queries()).containsOnlyKeys("ok");
        assertThat(parse("{\"a\":{\"url\":\"http://127.0.0.1:1\",\"queries\":{\"bad\":{\"path\":\"x\"}}}}").names())
                .isEmpty();
    }

    @Test
    @DisplayName("只接受本機網址，除非 allowRemote")
    void loopbackOnly() {
        assertThat(parse("{\"a\":{\"url\":\"http://192.168.1.141:8300\"," + Q + "}}").names()).isEmpty();
        assertThat(parse("{\"a\":{\"url\":\"http://127.0.0.1.evil.com:8300\"," + Q + "}}").names()).isEmpty();
        assertThat(parse("{\"a\":{\"url\":\"http://192.168.1.141:8300\",\"allowRemote\":true," + Q + "}}").names())
                .containsExactly("a");
        assertThat(parse("{\"a\":{\"url\":\"http://[::1]:8300\"," + Q + "}}").names()).containsExactly("a");
        assertThat(DataSourceConfig.isLoopback("127.0.0.5")).isTrue();
        assertThat(DataSourceConfig.isLoopback("localhost")).isTrue();
        assertThat(DataSourceConfig.isLoopback("10.10.2.11")).isFalse();
    }

    @Test
    @DisplayName("不合法的來源略過，不影響其他來源")
    void invalidEntriesSkipped() {
        DataSourceConfig c = parse("{"
                + "\"ok\":{\"url\":\"http://127.0.0.1:1\"," + Q + "},"
                + "\"bad name\":{\"url\":\"http://127.0.0.1:1\"," + Q + "},"
                + "\"db\":{\"type\":\"sqlite\",\"url\":\"http://127.0.0.1:1\"," + Q + "},"
                + "\"ftp\":{\"url\":\"ftp://127.0.0.1/\"," + Q + "},"
                + "\"nourl\":{" + Q + "},"
                + "\"q\":{\"url\":\"http://127.0.0.1:1/?x=1\"," + Q + "},"
                + "\"user\":{\"url\":\"http://u:p@127.0.0.1:1\"," + Q + "},"
                + "\"str\":\"http://127.0.0.1:1\"}");
        assertThat(c.names()).containsExactly("ok");
    }

    @Test
    @DisplayName("沒有 DataSources 或讀不到檔案：空設定")
    void missing() {
        assertThat(DataSourceConfig.parse(new JSONObject("{}")).names()).isEmpty();
        assertThat(DataSourceConfig.load("./no-such-env-" + System.nanoTime() + ".json").names()).isEmpty();
    }
}
