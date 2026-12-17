package org.gslab.mService.executor;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import org.gslab.datasource.DataRecord;
import org.gslab.datasource.DataSourceConfig;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class GetDataExecutorTest {

    static HttpServer server;
    static DataSourceConfig config;

    @BeforeAll
    static void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/api/summary", ex -> {
            byte[] b = "{\"revenue\":389515}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, b.length);
            try (OutputStream o = ex.getResponseBody()) {
                o.write(b);
            }
        });
        server.start();
        int closed;
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            closed = s.getLocalPort(); // 關掉後沒有人在聽
        }
        config = DataSourceConfig.parse(new JSONObject("{\"DataSources\":{"
                + "\"erp\":{\"url\":\"http://127.0.0.1:" + server.getAddress().getPort() + "\"},"
                + "\"down\":{\"url\":\"http://127.0.0.1:" + closed + "\"}}}"));
    }

    @AfterAll
    static void stop() {
        server.stop(0);
    }

    static Map<String, Object> task(String source, String path) {
        Map<String, Object> t = new HashMap<>();
        t.put("requestName", "r1");
        t.put("serviceName", "getData");
        t.put("source", source);
        t.put("path", path);
        return t;
    }

    @Test
    @DisplayName("成功：回傳 data 讀取紀錄，success=true")
    void success() throws Exception {
        Map<String, Object> r = getDataExecutor.run(task("erp", "/api/summary"), config, "NewNode-141");
        assertThat(r).containsEntry("success", true).containsEntry("nodeName", "NewNode-141");
        Map<String, Object> out = DataRecord.toResponse(DataRecord.find(r));
        assertThat(out.get("body")).isEqualTo("{\"revenue\":389515}");
        assertThat(out.get("verified")).isEqualTo(true);
    }

    @Test
    @DisplayName("失敗都回 success=false 與原因：沒有這個來源、路徑不允許、HTTP 404、連不上")
    void failures() {
        assertThat(getDataExecutor.run(task("wms", "/api/x"), config, "N").get("errorMessage").toString())
                .contains("has no data source wms");
        assertThat(getDataExecutor.run(task("erp", "/admin"), config, "N").get("errorMessage").toString())
                .contains("not allowed");
        assertThat(getDataExecutor.run(task("erp", null), config, "N").get("errorMessage").toString())
                .contains("path is required");
        Map<String, Object> nf = getDataExecutor.run(task("erp", "/api/nothing"), config, "N");
        assertThat(nf).containsEntry("success", false);
        assertThat(nf.get("errorMessage").toString()).contains("HTTP 404");
        assertThat(getDataExecutor.run(task("down", "/api/x"), config, "N").get("errorMessage").toString())
                .contains("cannot connect");
        assertThat(getDataExecutor.run(null, config, "N")).containsEntry("success", false);
    }
}
