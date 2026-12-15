package org.gslab.task;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 任務生命週期：這台節點目前在分派的請求（broker）、正在執行的任務（執行節點）、最近完成的請求。
 *
 * <ul>
 * <li>broker 一次只處理一個請求（{@code DistributionThreadExecutor} 依序處理佇列），所以「目前的請求」只有一個。</li>
 * <li>{@link #acceptResult}：逾時或取消後才回來的結果會被丟掉，不會被當成下一個請求的結果。</li>
 * <li>{@link #requestCancel}：取消目前的請求（broker 不再等，未回覆的節點記為取消）或佇列中的請求（輪到時直接略過）。
 *     已經在執行節點上跑的程式不會被中斷，它之後回來的結果會被丟掉。</li>
 * <li>{@code GET /api/tasks}、{@code GET /api/task/<id>} 讀這裡的資料（{@link #toJson}、{@link #find}）。</li>
 * <li>授權（任務安全閘門）：收集簽章時是 {@code AUTHORIZING}；每台執行節點的簽章數與 TPM 簽名的拒絕聲明記在
 *     {@code authorization}（{@link #authorization}）。所有執行節點都因授權不足拒絕執行時，請求結束為 {@code REFUSED}
 *     （和執行失敗分開）。</li>
 * </ul>
 */
public final class TaskTracker {

    public enum State { DISTRIBUTING, AUTHORIZING, WAITING, MERGING, DONE, FAILED, REFUSED, TIMEOUT, CANCELLED }

    /** 執行節點因授權不足拒絕執行（nodes 裡的值） */
    public static final String NODE_REFUSED = "refused";

    static final int RECENT_MAX = 30;
    static final int CANCEL_MAX = 100;

    private static final TaskTracker INSTANCE = new TaskTracker();

    public static TaskTracker get() {
        return INSTANCE;
    }

    /** 一個請求（broker 端）或一個任務（執行節點端） */
    static final class Entry {
        final String requestId;
        final String requestName;
        final String serviceName;
        final long startedAt;
        volatile long timeoutMs;
        volatile long roundDeadline;
        volatile State state;
        volatile long endedAt;
        volatile String note;
        volatile String initiator;
        final Map<String, String> nodes = new ConcurrentHashMap<>(); // nodeName → waiting/done/failed/refused/timeout/cancelled
        final Map<String, JSONObject> authorization = new ConcurrentHashMap<>(); // nodeName → 簽章收集結果
        volatile String refusalReason; // 第一個執行節點回報的拒絕理由

        Entry(String requestId, String requestName, String serviceName, long timeoutMs, State state, long now) {
            this.requestId = requestId;
            this.requestName = requestName;
            this.serviceName = serviceName;
            this.timeoutMs = timeoutMs;
            this.state = state;
            this.startedAt = now;
        }

        JSONObject toJson(boolean cancelRequested) {
            JSONObject o = new JSONObject()
                    .put("requestId", requestId)
                    .put("requestName", requestName == null ? "" : requestName)
                    .put("serviceName", serviceName == null ? "" : serviceName)
                    .put("state", state.name().toLowerCase())
                    .put("startedAt", startedAt)
                    .put("timeoutSec", timeoutMs / 1000);
            if (roundDeadline > 0 && endedAt == 0) {
                o.put("roundDeadline", roundDeadline);
            }
            if (endedAt > 0) {
                o.put("endedAt", endedAt).put("durationMs", endedAt - startedAt);
            }
            if (note != null) {
                o.put("note", note);
            }
            if (initiator != null) {
                o.put("initiator", initiator);
            }
            if (!nodes.isEmpty()) {
                o.put("nodes", new JSONObject(new LinkedHashMap<>(nodes)));
            }
            if (!authorization.isEmpty()) {
                o.put("authorization", new JSONObject(new LinkedHashMap<>(authorization)));
            }
            if (cancelRequested) {
                o.put("cancelRequested", true);
            }
            return o;
        }
    }

    private volatile Entry current;
    private final Deque<Entry> recent = new ArrayDeque<>();
    private final Map<String, Entry> executing = new ConcurrentHashMap<>();
    private final Set<String> cancelRequested = ConcurrentHashMap.newKeySet();
    private volatile Supplier<List<String>> queued = List::of;

    TaskTracker() {}

    /** 由 App 提供：佇列中還沒處理的 requestId */
    public void setQueueSupplier(Supplier<List<String>> supplier) {
        queued = supplier;
    }

    // ---------- broker 端 ----------

    public synchronized void begin(String requestId, String requestName, String serviceName, long timeoutMs) {
        Entry old = current;
        if (old != null && old.endedAt == 0) {
            finishEntry(old, State.FAILED, "superseded by " + requestId); // 不應該發生：上一個沒有正常結束
        }
        current = new Entry(requestId, requestName, serviceName, timeoutMs, State.DISTRIBUTING, now());
    }

    public void state(String requestId, State state) {
        Entry e = current;
        if (e != null && e.requestId.equals(requestId)) {
            e.state = state;
        }
    }

    /** 這一輪開始等結果（deadline 0 表示不限時） */
    public void roundDeadline(String requestId, long deadline) {
        Entry e = current;
        if (e != null && e.requestId.equals(requestId)) {
            e.roundDeadline = deadline;
            e.state = State.WAITING;
        }
    }

    /** 發起這個請求的設備（發起憑據裡的節點名稱與 EK） */
    public void initiator(String requestId, String initiator) {
        Entry e = current;
        if (e != null && e.requestId.equals(requestId)) {
            e.initiator = initiator;
        }
    }

    public void assigned(String requestId, String nodeName) {
        Entry e = current;
        if (e != null && e.requestId.equals(requestId) && !"disconnected".equals(e.nodes.get(nodeName))) {
            e.nodes.put(nodeName, "waiting"); // 送 TaskStart 前就斷線的節點維持 disconnected
        }
    }

    /** broker 為送往 nodeName 的任務收集簽章的結果（AuthorizationService.AttachResult#toJson） */
    public void authorization(String requestId, String nodeName, JSONObject result) {
        Entry e = current;
        if (e != null && e.requestId.equals(requestId) && nodeName != null && result != null) {
            e.authorization.put(nodeName, result);
        }
    }

    /** 執行節點回報：授權不足，沒有執行（在 {@link #acceptResult} 收下結果之後呼叫） */
    public void refused(String requestId, String nodeName, String reason) {
        Entry e = current;
        if (e != null && e.requestId.equals(requestId) && nodeName != null) {
            e.nodes.put(nodeName, NODE_REFUSED);
            if (e.refusalReason == null && reason != null) {
                e.refusalReason = reason;
            }
        }
    }

    /** 逾時、取消等：記錄這個節點的結果是 broker 代填的 */
    public void nodeOutcome(String requestId, String nodeName, String outcome) {
        Entry e = current;
        if (e != null && e.requestId.equals(requestId)) {
            e.nodes.put(nodeName, outcome);
        }
    }

    /**
     * 收到節點回來的結果時呼叫。
     *
     * @param resultRequestId 結果裡的 requestId（舊版節點可能沒有，視為目前的請求）
     * @return true 表示是目前請求的結果，可以收下；false 表示是之前請求（逾時或取消後）才回來的，要丟掉
     */
    public boolean acceptResult(String nodeName, Object resultRequestId, boolean success) {
        Entry e = current;
        if (e == null || e.endedAt > 0) {
            return false; // 沒有在等任何結果
        }
        if (resultRequestId != null && !e.requestId.equals(resultRequestId.toString())) {
            return false;
        }
        String prev = e.nodes.get(nodeName);
        if ("timeout".equals(prev) || "cancelled".equals(prev) || "disconnected".equals(prev)) {
            return false; // 已經由 broker 代填失敗結果
        }
        e.nodes.put(nodeName, success ? "done" : "failed");
        return true;
    }

    public synchronized void finish(String requestId, State state, String note) {
        Entry e = current;
        if (e != null && e.requestId.equals(requestId)) {
            finishEntry(e, state, note);
            current = null;
        }
        cancelRequested.remove(requestId);
    }

    /** 沒有開始就結束的請求（例如佇列中被取消）也記在最近紀錄 */
    public synchronized void record(String requestId, String requestName, String serviceName, State state, String note) {
        Entry e = new Entry(requestId, requestName, serviceName, 0, state, now());
        finishEntry(e, state, note);
        cancelRequested.remove(requestId);
    }

    private void finishEntry(Entry e, State state, String note) {
        // 正常結束、但每台執行節點都因授權不足沒有執行 → REFUSED（不是執行失敗）
        if (state == State.DONE && !e.nodes.isEmpty() && e.nodes.values().stream().allMatch(NODE_REFUSED::equals)) {
            state = State.REFUSED;
            if (note == null) {
                note = "Refused by authorization" + (e.refusalReason == null ? "" : ": " + e.refusalReason);
            }
        }
        e.state = state;
        e.endedAt = now();
        e.roundDeadline = 0;
        if (note != null) {
            e.note = note;
        }
        synchronized (recent) {
            recent.addFirst(e);
            while (recent.size() > RECENT_MAX) {
                recent.removeLast();
            }
        }
    }

    public String currentRequestId() {
        Entry e = current;
        return e == null ? null : e.requestId;
    }

    // ---------- 取消 ----------

    public enum CancelResult { CURRENT, QUEUED, UNKNOWN }

    public CancelResult requestCancel(String requestId) {
        if (requestId == null || requestId.isBlank()) {
            return CancelResult.UNKNOWN;
        }
        Entry e = current;
        CancelResult r;
        if (e != null && e.requestId.equals(requestId) && e.endedAt == 0) {
            r = CancelResult.CURRENT;
        } else if (queued.get().contains(requestId)) {
            r = CancelResult.QUEUED;
        } else {
            return CancelResult.UNKNOWN;
        }
        if (cancelRequested.size() < CANCEL_MAX) {
            cancelRequested.add(requestId);
        }
        return r;
    }

    public boolean isCancelRequested(String requestId) {
        return requestId != null && cancelRequested.contains(requestId);
    }

    /** 從佇列取出時檢查：被取消的請求直接略過 */
    public boolean consumeCancel(String requestId) {
        return requestId != null && cancelRequested.remove(requestId);
    }

    // ---------- 執行節點端 ----------

    public void workerStart(String requestId, String requestName, String serviceName) {
        if (requestId != null) {
            executing.put(requestId, new Entry(requestId, requestName, serviceName, 0, State.WAITING, now()));
        }
    }

    public void workerEnd(String requestId, boolean success, String note) {
        Entry e = requestId == null ? null : executing.remove(requestId);
        if (e != null) {
            finishEntry(e, success ? State.DONE : State.FAILED, note);
        }
    }

    // ---------- 查詢 ----------

    public JSONObject toJson() {
        Entry c = current;
        JSONObject o = new JSONObject();
        o.put("current", c == null ? JSONObject.NULL : c.toJson(isCancelRequested(c.requestId)));
        o.put("queued", new JSONArray(queued.get()));
        o.put("executing", list(executing.values()));
        synchronized (recent) {
            o.put("recent", list(recent));
        }
        return o;
    }

    /** @return 找不到時回傳 null */
    public JSONObject find(String requestId) {
        if (requestId == null) {
            return null;
        }
        Entry c = current;
        if (c != null && c.requestId.equals(requestId)) {
            return c.toJson(isCancelRequested(requestId)).put("where", "current");
        }
        if (queued.get().contains(requestId)) {
            JSONObject q = new JSONObject().put("requestId", requestId).put("state", "queued").put("where", "queue");
            return isCancelRequested(requestId) ? q.put("cancelRequested", true) : q;
        }
        Entry x = executing.get(requestId);
        if (x != null) {
            return x.toJson(false).put("where", "executing");
        }
        synchronized (recent) {
            for (Entry e : recent) {
                if (e.requestId.equals(requestId)) {
                    return e.toJson(false).put("where", "recent");
                }
            }
        }
        return null;
    }

    private JSONArray list(Collection<Entry> entries) {
        JSONArray a = new JSONArray();
        for (Entry e : new ArrayList<>(entries)) {
            a.put(e.toJson(false));
        }
        return a;
    }

    /** 測試用（其他套件的測試也會用到，所以是 public） */
    public synchronized void reset() {
        current = null;
        synchronized (recent) {
            recent.clear();
        }
        executing.clear();
        cancelRequested.clear();
        queued = List::of;
    }

    private static long now() {
        return System.currentTimeMillis();
    }
}
