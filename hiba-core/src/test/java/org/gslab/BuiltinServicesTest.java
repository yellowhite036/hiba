package org.gslab;

import static org.assertj.core.api.Assertions.assertThat;

import org.json.JSONObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class BuiltinServicesTest {

    @Test
    @DisplayName("節點舊的 service.json 沒有 getData：自動加上；已有的服務不覆蓋")
    void mergesMissingOnly() {
        JSONObject file = new JSONObject("{\"getFile\":{\"type\":\"java\",\"input\":[\"fileName\"]}}");
        JSONObject merged = AutoTrackStarter.withBuiltinServices(file);
        assertThat(merged.has("getFile")).isTrue();
        assertThat(merged.getJSONObject("getData").getJSONObject("build").getString("Executor"))
                .isEqualTo("getDataExecutor");
        assertThat(merged.getJSONObject("getData").getJSONArray("input").toList()).containsExactly("dataSource");

        JSONObject custom = new JSONObject("{\"getData\":{\"type\":\"java\",\"input\":[\"x\"]}}");
        assertThat(AutoTrackStarter.withBuiltinServices(custom).getJSONObject("getData").getJSONArray("input").toList())
                .containsExactly("x");
    }
}
