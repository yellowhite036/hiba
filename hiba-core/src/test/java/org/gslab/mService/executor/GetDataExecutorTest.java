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
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class GetDataExecutorTest {

    static HttpServer server;
    static DataSourceConfig config;
    static volatile String lastQuery;
    static volatile String lastBody;

    @BeforeAll
    static void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/api/summary", ex -> {
            lastQuery = ex.getRequestURI().getRawQuery();
            byte[] b = "{\"revenue\":389515}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, b.length);
            try (OutputStream o = ex.getResponseBody()) {
                o.write(b);
            }
        });
        server.createContext("/api/rows", ex -> {
            byte[] b = "{\"list\":[{\"NO\":\"A1\",\"X\":1},{\"NO\":\"A2\",\"X\":2}]}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, b.length);
            try (OutputStream o = ex.getResponseBody()) {
                o.write(b);
            }
        });
        server.createContext("/run", ex -> {
            lastBody = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            boolean ok = !lastBody.contains("BAD");
            byte[] b = (ok ? "{\"ok\":true}" : "{\"error\":\"第 1 步被擋下\"}").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(ok ? 200 : 422, b.length);
            try (OutputStream o = ex.getResponseBody()) {
                o.write(b);
            }
        });
        server.start();
        int closed;
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            closed = s.getLocalPort(); // 關掉後沒有人在聽
        }
        int port = server.getAddress().getPort();
        config = DataSourceConfig.parse(new JSONObject("{\"DataSources\":{"
                + "\"src\":{\"url\":\"http://127.0.0.1:" + port + "\",\"queries\":{"
                + "  \"summary\":{\"path\":\"/api/summary\",\"query\":{\"d\":\"{day}\"},"
                + "             \"params\":{\"day\":{\"type\":\"date\",\"required\":false}}},"
                + "  \"rows\":{\"path\":\"/api/rows\",\"rows\":\"$.list\",\"returns\":\"Thing\",\"fields\":{\"no\":\"NO\"}},"
                + "  \"run\":{\"method\":\"POST\",\"path\":\"/run\",\"body\":{\"script\":\"{script}\",\"variables\":\"{variables}\"},"
                + "    \"params\":{\"script\":{\"type\":\"string\",\"pattern\":\"(?s)\\\\{.*\\\\}\",\"maxLength\":3800},"
                + "               \"variables\":{\"type\":\"string\",\"pattern\":\"(?s)\\\\{.*\\\\}\",\"required\":false}}},"
                + "  \"missing\":{\"path\":\"/api/nothing\"},"
                + "  \"off\":{\"path\":\"/api/summary\",\"disabled\":true}}},"
                + "\"down\":{\"url\":\"http://127.0.0.1:" + closed + "\",\"queries\":{\"x\":{\"path\":\"/x\"}}}}}"));
    }

    @AfterAll
    static void stop() {
        server.stop(0);
    }

    static Map<String, Object> task(String source, String query, String params) {
        Map<String, Object> t = new HashMap<>();
        t.put("requestName", "r1");
        t.put("serviceName", "getData");
        t.put("source", source);
        t.put("query", query);
        if (params != null) {
            t.put("params", params);
        }
        return t;
    }

    static String error(Map<String, Object> r) {
        assertThat(r).containsEntry("success", false);
        return r.get("errorMessage").toString();
    }

    @Test
    @DisplayName("成功：回傳讀取紀錄，參數填進查詢字串，success=true")
    void success() throws Exception {
        Map<String, Object> r = getDataExecutor.run(task("src", "summary", "{\"day\":\"2026-12-17\"}"), config, "NewNode-141");
        assertThat(r).containsEntry("success", true).containsEntry("nodeName", "NewNode-141");
        assertThat(lastQuery).isEqualTo("d=2026-12-17");
        Map<String, Object> out = DataRecord.toResponse(DataRecord.find(r));
        assertThat(out.get("body")).isEqualTo("{\"revenue\":389515}");
        assertThat(out.get("verified")).isEqualTo(true);
        assertThat(out).containsEntry("query", "summary").containsEntry("params", "{\"day\":\"2026-12-17\"}");

        getDataExecutor.run(task("src", "summary", null), config, "N");
        assertThat(lastQuery).isNull(); // 沒填的選填參數整項拿掉
    }

    @Test
    @DisplayName("操作腳本：放在參數裡原樣送到執行服務，{變數} 和引號不會被改掉；服務拒絕時帶回原因")
    void script() {
        String script = "{\"name\":\"查訂單\",\"steps\":[{\"do\":\"fill\",\"css\":\"input[name='x']\",\"value\":\"{單號}{script}\"}],\"pad\":\""
                + "x".repeat(1000) + "\"}";
        String vars = "{\"單號\":\"CO7001-0020\"}";
        Map<String, Object> r = getDataExecutor.run(task("src", "run",
                new JSONObject().put("script", script).put("variables", vars).toString()), config, "N");
        assertThat(r).containsEntry("success", true);
        assertThat(new JSONObject(lastBody).getString("script")).isEqualTo(script);
        assertThat(new JSONObject(lastBody).getString("variables")).isEqualTo(vars);
        assertThat(error(getDataExecutor.run(task("src", "run",
                new JSONObject().put("script", "{\"a\":\"BAD\"}").toString()), config, "N"))).contains("422").contains("第 1 步被擋下");
        assertThat(new JSONObject(lastBody).isNull("variables")).isTrue();
    }

    @Test
    @DisplayName("rows／fields 在資料節點就整理好，回傳型別名稱與筆數")
    void shaped() throws Exception {
        Map<String, Object> out = DataRecord.toResponse(DataRecord.find(
                getDataExecutor.run(task("src", "rows", null), config, "N")));
        assertThat(out).containsEntry("returns", "Thing").containsEntry("rows", 2);
        assertThat(new JSONArray(out.get("body").toString()).getJSONObject(1).toMap()).isEqualTo(Map.of("no", "A2"));
        assertThat(out.get("sha256")).isNotEqualTo(out.get("sourceSha256"));
    }

    @Test
    @DisplayName("失敗都回 success=false 與原因：path 已停用、沒有來源／查詢、停用、參數錯、HTTP 404、連不上")
    void failures() {
        Map<String, Object> legacy = task("src", null, null);
        legacy.put("path", "/api/summary");
        assertThat(error(getDataExecutor.run(legacy, config, "N"))).contains("removed in v2");
        assertThat(error(getDataExecutor.run(task("wms", "x", null), config, "N"))).contains("has no data source wms");
        assertThat(error(getDataExecutor.run(task("src", "nope", null), config, "N")))
                .contains("has no query nope").contains("summary");
        assertThat(error(getDataExecutor.run(task("src", "off", null), config, "N"))).contains("disabled");
        assertThat(error(getDataExecutor.run(task("src", "summary", "{\"day\":\"tomorrow\"}"), config, "N")))
                .startsWith("Invalid parameter").contains("date");
        assertThat(error(getDataExecutor.run(task("src", "summary", "{\"x\":1}"), config, "N")))
                .contains("has no parameter(s) [x]");
        assertThat(error(getDataExecutor.run(task("src", "missing", null), config, "N"))).contains("HTTP 404");
        assertThat(error(getDataExecutor.run(task("down", "x", null), config, "N"))).contains("cannot connect");
        assertThat(getDataExecutor.run(null, config, "N")).containsEntry("success", false);
    }
}
