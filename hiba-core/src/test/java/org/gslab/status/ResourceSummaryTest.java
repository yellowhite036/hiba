package org.gslab.status;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ResourceSummaryTest {

    @Test
    @DisplayName("清單去掉重複，格式維持 [a, b]（網頁照這個格式解析）")
    void dedupe() {
        Map<String, Object> r = new HashMap<>();
        r.put("fileName", List.of("a.txt", "b.csv", "a.txt"));
        r.put("empty", List.of());
        r.put("nothing", null);
        assertThat(ResourceSummary.of(r, 10)).isEqualTo(Map.of("fileName", "[a.txt, b.csv]", "empty", "[]"));
    }

    @Test
    @DisplayName("檔案和資料查詢清單的上限比其他欄位大；超過就截斷並以 … 結尾")
    void limits() {
        List<String> many = IntStream.range(0, 200).mapToObj(i -> "file_" + i + ".txt").toList();
        Map<String, String> s = ResourceSummary.of(Map.of("fileName", many, "dataSource", many, "other", many), 10);
        assertThat(s.get("fileName")).hasSize(ResourceSummary.MAX_FILE_LIST_CHARS + 1).endsWith("…");
        assertThat(s.get("dataSource")).isEqualTo(s.get("fileName"));
        assertThat(s.get("other")).hasSize(ResourceSummary.MAX_CHARS + 1).endsWith("…");
    }

    @Test
    @DisplayName("鍵的數量有上限；沒有資源時回空的")
    void keys() {
        assertThat(ResourceSummary.of(Map.of("a", 1, "b", 2, "c", 3), 2)).hasSize(2);
        assertThat(ResourceSummary.of(null, 2)).isEmpty();
    }
}
