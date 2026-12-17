package org.gslab.datasource;

import static org.assertj.core.api.Assertions.assertThat;

import org.json.JSONObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class DataSourceConfigTest {

    private static DataSourceConfig parse(String dataSources) {
        return DataSourceConfig.parse(new JSONObject("{\"DataSources\":" + dataSources + "}"));
    }

    @Test
    @DisplayName("合法設定：預設值、網址結尾的 / 去掉、註解欄位略過")
    void validAndDefaults() {
        DataSourceConfig c = parse("{\"//\":\"x\","
                + "\"erp\":{\"url\":\"http://127.0.0.1:8300/\",\"allow\":[\"/api/\",\"/export/\"]},"
                + "\"scada\":{\"type\":\"HTTP\",\"url\":\"http://localhost:8300\",\"timeoutMs\":5,\"maxBytes\":999999999}}");
        assertThat(c.names()).containsExactly("erp", "scada");
        DataSourceConfig.Source erp = c.source("erp").orElseThrow();
        assertThat(erp.baseUrl().toString()).isEqualTo("http://127.0.0.1:8300");
        assertThat(erp.allow()).containsExactly("/api/", "/export/");
        assertThat(erp.timeoutMs()).isEqualTo(DataSourceConfig.DEFAULT_TIMEOUT_MS);
        DataSourceConfig.Source scada = c.source("scada").orElseThrow();
        assertThat(scada.allow()).containsExactly("/api/");
        assertThat(scada.timeoutMs()).isEqualTo(1_000); // 夾在 1–60 秒
        assertThat(scada.maxBytes()).isEqualTo(16 * 1024 * 1024);
        assertThat(c.has("erp")).isTrue();
        assertThat(c.has("wms")).isFalse();
        assertThat(c.has(null)).isFalse();
    }

    @Test
    @DisplayName("只接受本機網址，除非 allowRemote")
    void loopbackOnly() {
        assertThat(parse("{\"a\":{\"url\":\"http://192.168.1.141:8300\"}}").names()).isEmpty();
        assertThat(parse("{\"a\":{\"url\":\"http://127.0.0.1.evil.com:8300\"}}").names()).isEmpty();
        assertThat(parse("{\"a\":{\"url\":\"http://192.168.1.141:8300\",\"allowRemote\":true}}").names())
                .containsExactly("a");
        assertThat(parse("{\"a\":{\"url\":\"http://[::1]:8300\"}}").names()).containsExactly("a");
        assertThat(DataSourceConfig.isLoopback("127.0.0.5")).isTrue();
        assertThat(DataSourceConfig.isLoopback("localhost")).isTrue();
        assertThat(DataSourceConfig.isLoopback("10.10.2.11")).isFalse();
    }

    @Test
    @DisplayName("不合法的項目略過，不影響其他項目")
    void invalidEntriesSkipped() {
        DataSourceConfig c = parse("{"
                + "\"ok\":{\"url\":\"http://127.0.0.1:1\"},"
                + "\"bad name\":{\"url\":\"http://127.0.0.1:1\"},"
                + "\"db\":{\"type\":\"sqlite\",\"url\":\"http://127.0.0.1:1\"},"
                + "\"ftp\":{\"url\":\"ftp://127.0.0.1/\"},"
                + "\"nourl\":{},"
                + "\"q\":{\"url\":\"http://127.0.0.1:1/?x=1\"},"
                + "\"user\":{\"url\":\"http://u:p@127.0.0.1:1\"},"
                + "\"dots\":{\"url\":\"http://127.0.0.1:1\",\"allow\":[\"/api/../\"]},"
                + "\"rel\":{\"url\":\"http://127.0.0.1:1\",\"allow\":[\"api/\"]},"
                + "\"empty\":{\"url\":\"http://127.0.0.1:1\",\"allow\":[]},"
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
