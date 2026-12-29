package org.gslab;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.gslab.configuration.ServiceConfiguration;
import org.json.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SharedFilesTest {

    @TempDir
    Path dir;

    private final Map<String, Object> resource = new HashMap<>();
    private final AtomicInteger notified = new AtomicInteger();
    private ServiceConfiguration config;
    private SharedFiles files;

    @BeforeEach
    void setUp() throws IOException {
        Files.writeString(dir.resolve("old.txt"), "old");
        // 啟動時的清單：service.json 寫的 fixed.csv，加上掃到的 old.txt（各服務共用清單，會重複）
        resource.put("fileName", new ArrayList<>(List.of("fixed.csv", "old.txt", "old.txt")));
        config = new ServiceConfiguration("getFile", "java", List.of("fileName"), new JSONObject(resource), new JSONObject());
        files = new SharedFiles(dir.toFile(), resource, List.of(config), notified::incrementAndGet);
    }

    private List<Object> executorList() {
        return config.getResources().getJSONArray("fileName").toList();
    }

    @Test
    @DisplayName("沒有變動時不通知 broker")
    void unchanged() {
        assertFalse(files.scan());
        assertEquals(0, notified.get());
    }

    @Test
    @DisplayName("新檔案第二次掃描才公告，公告和執行端的清單一起更新")
    void addsAfterStable() throws IOException {
        Files.writeString(dir.resolve("new.pdf"), "x");
        assertFalse(files.scan());
        assertTrue(files.scan());
        assertEquals(List.of("fixed.csv", "new.pdf", "old.txt"), resource.get("fileName"));
        assertEquals(resource.get("fileName"), executorList());
        assertEquals(ArrayList.class, resource.get("fileName").getClass());
        assertEquals(1, notified.get());
        assertFalse(files.scan());
    }

    @Test
    @DisplayName("還在變大的檔案不公告")
    void waitsWhileGrowing() throws IOException {
        for (String s : List.of("a", "ab", "abc")) {
            Files.writeString(dir.resolve("big.zip"), s);
            assertFalse(files.scan());
        }
        assertTrue(files.scan());
    }

    @Test
    @DisplayName("刪掉的檔案移出清單，service.json 寫的保留；子資料夾不列")
    void removes() throws IOException {
        Files.delete(dir.resolve("old.txt"));
        Files.createDirectory(dir.resolve("NewNode-Win"));
        assertTrue(files.scan());
        assertEquals(List.of("fixed.csv"), resource.get("fileName"));
        assertEquals(List.of("fixed.csv"), executorList());
        assertFalse(files.scan());
    }

    @Test
    @DisplayName("已公告的檔案被改寫時不會暫時消失")
    void keepsModified() throws IOException {
        Files.writeString(dir.resolve("old.txt"), "changed content");
        assertFalse(files.scan());
        assertEquals(0, notified.get());
    }

    @Test
    @DisplayName("資料夾讀不到時保留原本的清單")
    void missingDir() throws IOException {
        Files.delete(dir.resolve("old.txt"));
        Files.delete(dir);
        assertFalse(files.scan());
        assertEquals(List.of("fixed.csv", "old.txt", "old.txt"), resource.get("fileName"));
    }
}
