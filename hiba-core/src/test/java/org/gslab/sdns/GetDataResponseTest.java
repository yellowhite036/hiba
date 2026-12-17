package org.gslab.sdns;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import org.gslab.datasource.DataRecord;
import org.gslab.model.RequestId;
import org.gslab.model.response.UnifiedError;
import org.gslab.model.response.UnifiedResponse;
import org.json.JSONObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** getData 的 HTTP 回應：data 放讀到的內容，不是檔案傳輸結果 */
class GetDataResponseTest {

    static final RequestId ID = RequestId.generate();

    @Test
    @DisplayName("成功：data 有解壓後的 body、解析後的 json、verified=true")
    void success() throws Exception {
        byte[] body = "{\"機台\":\"M01\"}".getBytes(StandardCharsets.UTF_8);
        Map<String, Object> rec = new HashMap<>();
        rec.put("source", "scada");
        rec.put("node", "NewNode-12");
        rec.put("contentType", "application/json");
        rec.put("sha256", DataRecord.sha256Hex(body));
        rec.put("bodyGzip", DataRecord.gzip(body));
        Map<String, Object> result = new HashMap<>(Map.of("success", true, "data", rec));

        UnifiedResponse<Map<String, Object>> r = HttpRequestHandler.dataResponse("r1", ID, "getData", result);
        assertThat(r.toMap()).containsEntry("success", true);
        JSONObject json = new JSONObject(r.toMap());
        JSONObject data = json.getJSONObject("data");
        assertThat(data.getString("body")).isEqualTo("{\"機台\":\"M01\"}");
        assertThat(data.getJSONObject("json").getString("機台")).isEqualTo("M01");
        assertThat(data.getBoolean("verified")).isTrue();
        assertThat(data.has("bodyGzip")).isFalse();
    }

    @Test
    @DisplayName("失敗：帶回原因與錯誤碼")
    void failures() {
        UnifiedResponse<Map<String, Object>> nf = HttpRequestHandler.dataResponse("r1", ID, "getData",
                new HashMap<>(Map.of("success", false, "errorMessage", "No node in reach provides data source plm")));
        assertThat(nf.getError().getCode()).isEqualTo(UnifiedError.ErrorCode.RESOURCE_NOT_FOUND);
        assertThat(nf.getError().getMessage()).contains("plm");

        UnifiedResponse<Map<String, Object>> auth = HttpRequestHandler.dataResponse("r1", ID, "getData",
                new HashMap<>(Map.of("success", false, "errorMessage", "NewNode-12: Unauthorized: 2/5 signatures")));
        assertThat(auth.getError().getCode()).isEqualTo(UnifiedError.ErrorCode.UNAUTHORIZED);

        UnifiedResponse<Map<String, Object>> none = HttpRequestHandler.dataResponse("r1", ID, "getData", null);
        assertThat(none.getError().getMessage()).isEqualTo("No data returned");
        assertThat(new JSONObject(none.toMap()).getBoolean("success")).isFalse();
    }
}
