package org.gslab.context;

import io.netty.channel.Channel;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.gslab.model.RequestId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 请求上下文管理器 - 替代ChannelRegistry
 *
 * 职责：
 * 1. 管理所有活跃请求的生命周期
 * 2. 自动超时清理（防止内存泄漏）
 * 3. 提供查询接口
 *
 * 线程安全：使用ConcurrentHashMap
 */
public class RequestManager {

    private static final Logger logger = LoggerFactory.getLogger(RequestManager.class);

    /** 活跃请求Map - requestId -> RequestContext */
    private final Map<RequestId, RequestContext> activeRequests = new ConcurrentHashMap<>();

    /**
     * 请求等待者Map - requestId -> waiter Channel
     * 独立于RequestContext，允许动态更新
     * 替代旧的ChannelRegistry.requestResultWaiters模式
     */
    private final Map<RequestId, Channel> requestWaiters = new ConcurrentHashMap<>();

    /** 結果比請求節點的等待連線（WaitingRequestMessage）先好時，結果最多留這麼久 */
    public static final long HELD_FINISH_TTL_MS = 60_000;

    private record Held(Object message, long at) {}

    /** 等待連線還沒登記時先留著的結果；與 requestWaiters 的「查詢＋登記」一起由 waiterLock 保護 */
    private final Map<RequestId, Held> heldFinishes = new java.util.HashMap<>();

    private final Object waiterLock = new Object();

    /** 遠端節點送來、由本機分派的請求：請求節點之後會用另一條連線送 WaitingRequestMessage */
    private final Map<RequestId, Long> expectedWaiters = new ConcurrentHashMap<>();

    /** 超时清理定时器 */
    private final ScheduledExecutorService timeoutCleaner = Executors.newScheduledThreadPool(1, r -> {
        Thread t = new Thread(r, "RequestManager-TimeoutCleaner");
        t.setDaemon(true);
        return t;
    });

    public RequestManager() {
        // 启动定期清理任务（每10秒检查一次）
        timeoutCleaner.scheduleAtFixedRate(this::cleanupTimeoutRequests, 10, 10, TimeUnit.SECONDS);
        logger.atInfo().log("RequestManager initialized with periodic timeout cleanup (10s interval)");
    }

    // ==================== 请求生命周期 ====================

    /**
     * 注册新请求
     *
     * @param ctx RequestContext to register
     * @return 注册的RequestContext
     */
    public RequestContext registerRequest(RequestContext ctx) {
        // 注册到活跃请求Map
        activeRequests.put(ctx.requestId, ctx);

        logger.atDebug().addKeyValue("requestId", ctx.requestId).log("Registered request: {}", ctx);

        // 调度超时清理
        long timeoutMs = ctx.getTimeoutMs();
        timeoutCleaner.schedule(() -> handleTimeout(ctx.requestId), timeoutMs, TimeUnit.MILLISECONDS);

        return ctx;
    }

    /**
     * 完成请求（成功）
     */
    public void completeRequest(RequestId requestId, Map<String, Object> result) {
        RequestContext ctx = activeRequests.remove(requestId);
        requestWaiters.remove(requestId); // 同时清理waiter
        if (ctx != null) {
            ctx.complete(result);
            logger.atDebug().addKeyValue("requestId", requestId).log("Request completed: {}", requestId);
        } else {
            logger.atWarn()
                    .addKeyValue("requestId", requestId)
                    .log("Attempted to complete unknown request: {}", requestId);
        }
    }

    /**
     * 请求失败
     */
    public void failRequest(RequestId requestId, Throwable cause) {
        RequestContext ctx = activeRequests.remove(requestId);
        requestWaiters.remove(requestId); // 同时清理waiter
        if (ctx != null) {
            ctx.fail(cause);
            logger.atError().addKeyValue("requestId", requestId).log("Request {} failed: {}", requestId, cause);
        } else {
            logger.atWarn().addKeyValue("requestId", requestId).log("Attempted to fail unknown request: {}", requestId);
        }
    }

    /**
     * 处理请求超时
     */
    private void handleTimeout(RequestId requestId) {
        RequestContext ctx = activeRequests.remove(requestId);
        requestWaiters.remove(requestId); // 同时清理waiter
        if (ctx != null && !ctx.getResultFuture().isDone()) {
            ctx.timeout();
            logger.atWarn()
                    .addKeyValue("requestId", requestId)
                    .log("Request timeout: {} ({}ms)", requestId, ctx.getTimeoutMs());
        }
    }

    /**
     * 定期清理超时请求
     */
    private void cleanupTimeoutRequests() {
        long now = System.currentTimeMillis();
        int cleanedCount = 0;

        for (Map.Entry<RequestId, RequestContext> entry : activeRequests.entrySet()) {
            RequestContext ctx = entry.getValue();
            if (now > ctx.deadline && !ctx.getResultFuture().isDone()) {
                RequestId requestId = entry.getKey();
                activeRequests.remove(requestId);
                requestWaiters.remove(requestId); // 同时清理waiter
                ctx.timeout();
                cleanedCount++;
            }
        }

        if (cleanedCount > 0) {
            logger.atWarn().log("Cleaned up {} timeout requests", cleanedCount);
        }
    }

    // ==================== 查询接口 ====================

    /**
     * 获取请求上下文
     */
    public RequestContext getRequest(RequestId requestId) {
        return activeRequests.get(requestId);
    }

    /**
     * 检查请求是否存在
     */
    public boolean hasRequest(RequestId requestId) {
        return activeRequests.containsKey(requestId);
    }

    /**
     * 获取所有活跃请求ID
     */
    public Set<RequestId> getActiveRequestIds() {
        return activeRequests.keySet();
    }

    /**
     * 获取活跃请求数量
     */
    public int getActiveRequestCount() {
        return activeRequests.size();
    }

    // ==================== Channel管理接口 (替代ChannelRegistry) ====================

    /**
     * 注册请求等待者的Channel
     * 替代 ChannelRegistry.registerRequestWaiter()
     *
     * 这个方法总是覆盖已存在的waiter，确保最新的等待通道被使用
     */
    public void registerWaiter(RequestId requestId, Channel channel) {
        requestWaiters.put(requestId, channel);
        logger.atDebug()
                .addKeyValue("requestId", requestId)
                .addKeyValue("channel", channel)
                .log("Registered waiter for request {}, channel: {}", requestId, channel);
    }

    /**
     * 登記等待連線；結果已經先好了（{@link #waiterOrHold} 留著）時不登記，改回傳那則訊息讓呼叫端直接送出。
     *
     * @return 先好的結果訊息，沒有時為 null
     */
    public Object registerWaiterOrTakeHeld(RequestId requestId, Channel channel) {
        synchronized (waiterLock) {
            purgeExpiredHeld();
            Held held = heldFinishes.remove(requestId);
            if (held != null) {
                return held.message();
            }
            registerWaiter(requestId, channel);
            return null;
        }
    }

    /**
     * 取得等待連線；還沒登記時把 message 留著，等 {@link #registerWaiterOrTakeHeld} 取走。
     *
     * @return 等待連線，沒有時為 null（message 已留著）
     */
    public Channel waiterOrHold(RequestId requestId, Object message) {
        synchronized (waiterLock) {
            Channel ch = requestWaiters.get(requestId);
            if (ch != null) {
                return ch;
            }
            purgeExpiredHeld();
            heldFinishes.put(requestId, new Held(message, System.currentTimeMillis()));
            return null;
        }
    }

    /** 記下這個請求之後會有等待連線（遠端節點送來、本機收下分派時呼叫） */
    public void expectWaiter(RequestId requestId) {
        long now = System.currentTimeMillis();
        if (expectedWaiters.size() > 1000) {
            expectedWaiters.values().removeIf(t -> t < now - 600_000);
        }
        expectedWaiters.put(requestId, now);
    }

    /** 不再等這個請求的等待連線（例如佇列滿了、沒有收下） */
    public void unexpectWaiter(RequestId requestId) {
        expectedWaiters.remove(requestId);
    }

    /**
     * 要送檔案與結果給請求節點前呼叫：遠端請求的等待連線還沒登記時，最多等 maxMs。
     * 任務很快做完時（例如 1 秒內），請求節點的等待連線可能還在做 TLS 確認；不等的話檔案和結果都送不出去。
     *
     * @return 等待連線；不是遠端請求、或等不到時為 null（本機請求的結果另外處理）
     */
    public Channel awaitWaiter(RequestId requestId, long maxMs) throws InterruptedException {
        Long expectedSince = expectedWaiters.remove(requestId);
        Channel ch = requestWaiters.get(requestId);
        if (expectedSince == null || ch != null) {
            return ch;
        }
        long start = System.currentTimeMillis();
        long end = start + maxMs;
        while (System.currentTimeMillis() < end) {
            Thread.sleep(50);
            ch = requestWaiters.get(requestId);
            if (ch != null) {
                logger.atInfo()
                        .addKeyValue("requestId", requestId)
                        .log("Waited {} ms for the requester's waiting connection", System.currentTimeMillis() - start);
                return ch;
            }
        }
        logger.atWarn()
                .addKeyValue("requestId", requestId)
                .log("The requester's waiting connection did not arrive within {} ms", maxMs);
        return null;
    }

    /** 目前留著的結果數（測試用） */
    int heldFinishCount() {
        synchronized (waiterLock) {
            return heldFinishes.size();
        }
    }

    private void purgeExpiredHeld() {
        long cutoff = System.currentTimeMillis() - HELD_FINISH_TTL_MS;
        heldFinishes.values().removeIf(h -> h.at() < cutoff);
    }

    /**
     * 获取请求等待者的Channel
     * 替代从ChannelRegistry.getRequestResultWaiterList()查询
     *
     * @return waiter channel, 如果不存在返回null
     */
    public Channel getWaiterChannel(RequestId requestId) {
        return requestWaiters.get(requestId);
    }

    /**
     * 移除请求等待者
     * 替代 ChannelRegistry.removeRequestResultWaiter()
     *
     * @return 被移除的channel，如果不存在返回null
     */
    public Channel removeWaiter(RequestId requestId) {
        Channel removed = requestWaiters.remove(requestId);
        if (removed != null) {
            logger.atDebug().addKeyValue("requestId", requestId).log("Removed waiter for request {}", requestId);
        }
        return removed;
    }

    /**
     * 获取所有请求等待者的Channel Map
     * 替代 ChannelRegistry.getRequestResultWaiterList()
     *
     * 现在直接返回独立的requestWaiters map，不再从RequestContext提取
     */
    public Map<RequestId, Channel> getAllRequestWaiters() {
        return new ConcurrentHashMap<>(requestWaiters);
    }

    /**
     * 获取所有上游Broker等待者的Channel Map
     * 替代 ChannelRegistry.getUpperBrokerRequestResultWaiterList()
     */
    public Map<RequestId, Channel> getAllUpperBrokerWaiters() {
        Map<RequestId, Channel> waiters = new ConcurrentHashMap<>();
        for (Map.Entry<RequestId, RequestContext> entry : activeRequests.entrySet()) {
            if (entry.getValue().upstreamBrokerChannel != null) {
                waiters.put(entry.getKey(), entry.getValue().upstreamBrokerChannel);
            }
        }
        return waiters;
    }

    /**
     * 获取请求的原始数据
     * 替代 ChannelRegistry.getOriginalRequestInfo()
     */
    public Map<String, Object> getOriginalRequestInfo(RequestId requestId) {
        RequestContext ctx = activeRequests.get(requestId);
        return ctx != null ? ctx.requestData : null;
    }

    /**
     * 移除请求（替代ChannelRegistry的remove操作）
     * 与completeRequest类似，但不设置结果
     */
    public RequestContext removeRequest(RequestId requestId) {
        return activeRequests.remove(requestId);
    }

    // ==================== 生命周期管理 ====================

    /**
     * 关闭RequestManager
     */
    public void shutdown() {
        logger.atInfo().log("Shutting down RequestManager. Active requests: {}", activeRequests.size());

        // 停止定时器
        timeoutCleaner.shutdown();
        try {
            if (!timeoutCleaner.awaitTermination(5, TimeUnit.SECONDS)) {
                timeoutCleaner.shutdownNow();
            }
        } catch (InterruptedException e) {
            timeoutCleaner.shutdownNow();
            Thread.currentThread().interrupt();
        }

        // 取消所有未完成的请求
        for (RequestContext ctx : activeRequests.values()) {
            if (!ctx.getResultFuture().isDone()) {
                ctx.fail(new IllegalStateException("RequestManager shutdown"));
            }
        }

        activeRequests.clear();
        logger.atInfo().log("RequestManager shutdown complete");
    }
}
