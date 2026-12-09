package org.gslab.sdns;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.gslab.task.TaskTracker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 節點在任務進行中斷線：broker 直接替它填入失敗結果（以前 App 這裡一定丟 NullPointerException） */
class NodeDisconnectTest {

    private final Map<String, Map<String, Object>> distributed = new ConcurrentHashMap<>();
    private final Map<String, Map<String, Object>> results = new ConcurrentHashMap<>();
    private final ArrayList<Map<String, Object>> failed = new ArrayList<>();
    private DistributionThreadExecutor executor;

    @BeforeEach
    void setUp() {
        TaskTracker.get().reset();
        executor = new DistributionThreadExecutor(
                null, null, new ConcurrentHashMap<>(), distributed, results, null, failed, null, null, null, null,
                null, null, null, null);
        Map<String, Object> task = new HashMap<>();
        task.put("requestName", "getFile");
        task.put("serviceName", "getFile");
        distributed.put("n1", task);
        distributed.put("n2", new HashMap<>(task));
        TaskTracker.get().begin("r1", "getFile", "getFile", 300_000);
        TaskTracker.get().assigned("r1", "n1");
        TaskTracker.get().assigned("r1", "n2");
    }

    @AfterEach
    void tearDown() {
        TaskTracker.get().reset();
    }

    @Test
    @DisplayName("斷線的節點記成失敗，只處理一次；之後它的結果不收")
    void recordsFailureOnce() {
        executor.nodeDisconnected("n1");
        executor.nodeDisconnected("n1");

        assertThat(results).containsOnlyKeys("n1");
        Map<String, Object> r = results.get("n1");
        assertThat(r.get("success")).isEqualTo(false);
        assertThat(r.get("disconnected")).isEqualTo(true);
        assertThat(r.get("requestId")).isEqualTo("r1");
        assertThat((String) r.get("error")).contains("n1").contains("disconnected");
        assertThat(failed).hasSize(1);
        assertThat(TaskTracker.get().find("r1").getJSONObject("nodes").getString("n1")).isEqualTo("disconnected");
        assertThat(TaskTracker.get().acceptResult("n1", "r1", true)).isFalse();
        assertThat(TaskTracker.get().acceptResult("n2", "r1", true)).isTrue();
    }

    @Test
    @DisplayName("沒有分派任務或已經有結果的節點：不做事")
    void ignoresOthers() {
        results.put("n2", Map.of("success", true));
        executor.nodeDisconnected("n2");
        executor.nodeDisconnected("nX");
        assertThat(results.get("n2")).isEqualTo(Map.of("success", true));
        assertThat(results).doesNotContainKey("nX");
        assertThat(failed).isEmpty();
    }

    @Test
    @DisplayName("送 TaskStart 前就斷線：之後的 assigned 不會把狀態改回 waiting")
    void disconnectBeforeAssigned() {
        executor.nodeDisconnected("n2");
        TaskTracker.get().assigned("r1", "n2");
        assertThat(TaskTracker.get().find("r1").getJSONObject("nodes").getString("n2")).isEqualTo("disconnected");
    }
}
