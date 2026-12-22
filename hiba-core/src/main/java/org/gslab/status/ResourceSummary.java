package org.gslab.status;

import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * 節點狀態報告裡的資源摘要：把資源資料縮成少量「鍵 → 短字串」，避免報告過大。
 * 清單先去掉重複；檔案清單（fileName）和資料查詢清單（dataSource）給讀檔網頁用，長度上限比其他欄位大。超過上限時截斷並以「…」結尾。
 */
public final class ResourceSummary {

    static final int MAX_CHARS = 120;
    static final int MAX_FILE_LIST_CHARS = 600;
    private static final Set<String> READ_LISTS = Set.of("fileName", "dataSource");

    private ResourceSummary() {}

    public static Map<String, String> of(Map<String, Object> resource, int maxKeys) {
        Map<String, String> summary = new HashMap<>();
        if (resource == null) {
            return summary;
        }
        for (Map.Entry<String, Object> e : new HashMap<>(resource).entrySet()) {
            if (summary.size() >= maxKeys) {
                break;
            }
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            Object v = e.getValue() instanceof Collection<?> c ? new LinkedHashSet<>(c) : e.getValue();
            String value = String.valueOf(v);
            int max = READ_LISTS.contains(e.getKey()) ? MAX_FILE_LIST_CHARS : MAX_CHARS;
            if (value.length() > max) {
                value = value.substring(0, max) + "…";
            }
            summary.put(e.getKey(), value);
        }
        return summary;
    }
}
