package org.gslab.task;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.json.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class TaskTrackerTest {

    private TaskTracker t;
    private final List<String> queue = new ArrayList<>();

    @BeforeEach
    void setUp() {
        t = new TaskTracker();
        t.setQueueSupplier(() -> List.copyOf(queue));
    }

    @Test
    @DisplayName("目前請求的結果收下；別的請求或請求結束後才回來的結果丟掉")
    void acceptsOnlyCurrentRequest() {
        assertThat(t.acceptResult("n1", "r1", true)).as("沒有在等任何請求").isFalse();
        t.begin("r1", "getFile", "getFile", 300_000);
        t.assigned("r1", "n1");
        t.assigned("r1", "n2");
        assertThat(t.acceptResult("n1", "r1", true)).isTrue();
        assertThat(t.acceptResult("n2", "r0", true)).as("上一個請求的結果").isFalse();
        assertThat(t.acceptResult("n2", null, false)).as("舊版節點沒有 requestId").isTrue();
        t.finish("r1", TaskTracker.State.DONE, null);
        assertThat(t.acceptResult("n1", "r1", true)).as("請求已結束").isFalse();
        assertThat(t.acceptResult("n1", null, true)).as("請求已結束（沒有 requestId）").isFalse();
    }

    @Test
    @DisplayName("broker 已代填逾時結果的節點，之後回來的結果丟掉")
    void dropsAfterTimeout() {
        t.begin("r1", "getFile", "getFile", 1000);
        t.assigned("r1", "n1");
        t.nodeOutcome("r1", "n1", "timeout");
        assertThat(t.acceptResult("n1", "r1", true)).isFalse();
        JSONObject cur = t.find("r1");
        assertThat(cur.getString("where")).isEqualTo("current");
        assertThat(cur.getJSONObject("nodes").getString("n1")).isEqualTo("timeout");
    }

    @Test
    @DisplayName("取消：目前的請求、佇列中的請求；不認得的回 UNKNOWN")
    void cancel() {
        t.begin("r1", "a", "s", 0);
        queue.add("r2");
        assertThat(t.requestCancel("r1")).isEqualTo(TaskTracker.CancelResult.CURRENT);
        assertThat(t.isCancelRequested("r1")).isTrue();
        assertThat(t.requestCancel("r2")).isEqualTo(TaskTracker.CancelResult.QUEUED);
        assertThat(t.requestCancel("r9")).isEqualTo(TaskTracker.CancelResult.UNKNOWN);
        assertThat(t.requestCancel(" ")).isEqualTo(TaskTracker.CancelResult.UNKNOWN);
        assertThat(t.find("r2").getBoolean("cancelRequested")).isTrue();

        t.finish("r1", TaskTracker.State.CANCELLED, "Cancelled");
        assertThat(t.isCancelRequested("r1")).as("結束後清掉").isFalse();
        assertThat(t.requestCancel("r1")).as("已結束的不能取消").isEqualTo(TaskTracker.CancelResult.UNKNOWN);

        queue.clear();
        assertThat(t.consumeCancel("r2")).isTrue();
        assertThat(t.consumeCancel("r2")).isFalse();
        t.record("r2", "a", "s", TaskTracker.State.CANCELLED, "Cancelled while queued");
        assertThat(t.find("r2").getString("state")).isEqualTo("cancelled");
    }

    @Test
    @DisplayName("最近紀錄最多保留 " + TaskTracker.RECENT_MAX + " 筆，新的在前")
    void recentCap() {
        for (int i = 0; i < TaskTracker.RECENT_MAX + 5; i++) {
            t.begin("r" + i, "a", "s", 1000);
            t.finish("r" + i, TaskTracker.State.DONE, null);
        }
        JSONObject j = t.toJson();
        assertThat(j.getJSONArray("recent").length()).isEqualTo(TaskTracker.RECENT_MAX);
        assertThat(j.getJSONArray("recent").getJSONObject(0).getString("requestId"))
                .isEqualTo("r" + (TaskTracker.RECENT_MAX + 4));
        assertThat(t.find("r0")).as("最舊的已移除").isNull();
        assertThat(j.isNull("current")).isTrue();
    }

    @Test
    @DisplayName("toJson：目前請求、佇列、執行中、最近紀錄")
    void json() {
        queue.add("q1");
        t.begin("r1", "getFile", "getFile", 300_000);
        t.roundDeadline("r1", System.currentTimeMillis() + 300_000);
        t.workerStart("w1", "train", "trainDeepModel");
        JSONObject j = t.toJson();
        JSONObject cur = j.getJSONObject("current");
        assertThat(cur.getString("state")).isEqualTo("waiting");
        assertThat(cur.getLong("timeoutSec")).isEqualTo(300);
        assertThat(cur.has("roundDeadline")).isTrue();
        assertThat(j.getJSONArray("queued").getString(0)).isEqualTo("q1");
        assertThat(j.getJSONArray("executing").getJSONObject(0).getString("requestId")).isEqualTo("w1");
        assertThat(t.find("w1").getString("where")).isEqualTo("executing");

        t.workerEnd("w1", false, "boom");
        JSONObject w = t.find("w1");
        assertThat(w.getString("where")).isEqualTo("recent");
        assertThat(w.getString("state")).isEqualTo("failed");
        assertThat(w.getString("note")).isEqualTo("boom");
    }

    @Test
    @DisplayName("上一個請求沒有結束就開始新的：舊的記成失敗")
    void superseded() {
        t.begin("r1", "a", "s", 0);
        t.begin("r2", "a", "s", 0);
        assertThat(t.currentRequestId()).isEqualTo("r2");
        assertThat(t.find("r1").getString("state")).isEqualTo("failed");
    }

    @Test
    @DisplayName("TaskFailure 的欄位：requestId 是字串，merge 需要的欄位都有")
    void failureShape() {
        Map<String, Object> f = TaskFailure.of("getFile", 42, "getFile", "n1", "Timed out", "timedOut");
        assertThat(f.get("requestId")).isEqualTo("42");
        assertThat(f.get("success")).isEqualTo(false);
        assertThat(f.get("transferred")).isEqualTo(false);
        assertThat(f.get("timedOut")).isEqualTo(true);
        assertThat(f.get("error")).isEqualTo("Timed out");
        assertThat(f.get("nodeName")).isEqualTo("n1");
    }

    @Test
    @DisplayName("所有執行節點都因授權不足拒絕 → REFUSED（附第一個理由）；只有部分拒絕 → 仍是 DONE")
    void refusedWhenEveryNodeRefuses() {
        t.begin("r1", "getFile", "getFile", 300_000);
        t.state("r1", TaskTracker.State.AUTHORIZING);
        assertThat(t.find("r1").getString("state")).isEqualTo("authorizing");
        t.authorization("r1", "n1", new JSONObject().put("signatures", 1).put("majority", false));
        t.state("r1", TaskTracker.State.DISTRIBUTING);
        t.assigned("r1", "n1");
        t.assigned("r1", "n2");
        assertThat(t.acceptResult("n1", "r1", false)).isTrue();
        t.refused("r1", "n1", "Unauthorized: only 1 valid validator signatures, need 3");
        assertThat(t.acceptResult("n2", "r1", false)).isTrue();
        t.refused("r1", "n2", "Unauthorized: other");
        t.finish("r1", TaskTracker.State.DONE, null);

        JSONObject r = t.find("r1");
        assertThat(r.getString("state")).isEqualTo("refused");
        assertThat(r.getString("note")).isEqualTo(
                "Refused by authorization: Unauthorized: only 1 valid validator signatures, need 3");
        assertThat(r.getJSONObject("nodes").getString("n1")).isEqualTo("refused");
        assertThat(r.getJSONObject("authorization").getJSONObject("n1").getInt("signatures")).isEqualTo(1);

        t.begin("r2", "getFile", "getFile", 300_000);
        t.assigned("r2", "n1");
        t.assigned("r2", "n2");
        t.acceptResult("n1", "r2", false);
        t.refused("r2", "n1", "Unauthorized: x");
        t.acceptResult("n2", "r2", true);
        t.finish("r2", TaskTracker.State.DONE, null);
        assertThat(t.find("r2").getString("state")).isEqualTo("done");

        t.begin("r3", "getFile", "getFile", 300_000);
        t.assigned("r3", "n1");
        t.acceptResult("n1", "r3", false);
        t.refused("r3", "n1", "x");
        t.finish("r3", TaskTracker.State.TIMEOUT, "Some nodes did not reply in time");
        assertThat(t.find("r3").getString("state")).as("逾時、取消不改成 REFUSED").isEqualTo("timeout");
    }
}
