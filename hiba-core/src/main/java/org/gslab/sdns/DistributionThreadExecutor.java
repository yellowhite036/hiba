package org.gslab.sdns;

import io.netty.channel.Channel;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Map.Entry;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;
import org.gslab.Distributor;
import org.gslab.Executor;
import org.gslab.HiBAService;
import org.gslab.authorization.AuthorizationService;
import org.gslab.authorization.InitiatorStamp;
import org.gslab.context.RequestContext;
import org.gslab.context.RequestManager;
import org.gslab.message_hiba.RequestFinishMessage;
import org.gslab.message_hiba.TaskStartMessage;
import org.gslab.model.RequestId;
import org.gslab.model.TaskAssignment;
import org.gslab.model.TaskRequest;
import org.gslab.task.TaskDataAdapter;
import org.gslab.task.TaskFailure;
import org.gslab.task.TaskTimeouts;
import org.gslab.task.TaskTracker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Dedicated class for distribution thread execution logic
 * Extracted from App.java to improve readability and maintainability
 */
public class DistributionThreadExecutor implements Runnable {

    private static final Logger logger = LoggerFactory.getLogger(DistributionThreadExecutor.class);

    private final HiBANetwork network;
    private final BlockingQueue<Map<String, Object>> requestQueue;
    private final Map<String, Map<String, Object>> resourceList;
    private final Map<String, Map<String, Object>> taskDistributeList;
    private final Map<String, Map<String, Object>> taskResultList;
    private final RequestManager requestManager;
    private final ArrayList<Map<String, Object>> failedTaskList;
    private final TaskExecutorProvider taskExecutorProvider;
    private final Map<String, HiBAService> serviceList;
    private final Map<String, Object> localResource;
    private final AtomicInteger distributeNodes;

    private Distributor distributor = null;
    private Boolean reassignTask = false;

    /** 這個請求最後的結果（記在 TaskTracker） */
    private TaskTracker.State outcome;
    private String outcomeNote;

    // Callback to get service from App
    private final ServiceProvider serviceProvider;

    @FunctionalInterface
    public interface ServiceProvider {
        HiBAService getService(String serviceName);
    }

    // Callback to get all resources
    private final ResourceProvider resourceProvider;

    @FunctionalInterface
    public interface ResourceProvider {
        Map<String, Object> getAllResource();
    }

    // Callback to output response
    private final ResponseOutputter responseOutputter;

    @FunctionalInterface
    public interface ResponseOutputter {
        void outputResponse(String requestName, RequestId requestId, Map<String, Object> result);
    }

    // Node disconnect handler
    private final NodeDisconnectHandler nodeDisconnectHandler;

    @FunctionalInterface
    public interface NodeDisconnectHandler {
        void handleNodeDisconnect(String nodeName);
    }

    // Callback to get task executor dynamically (to handle executor replacement)
    @FunctionalInterface
    public interface TaskExecutorProvider {
        ExecutorService getTaskExecutor();
    }

    public DistributionThreadExecutor(
            HiBANetwork network,
            BlockingQueue<Map<String, Object>> requestQueue,
            Map<String, Map<String, Object>> resourceList,
            Map<String, Map<String, Object>> taskDistributeList,
            Map<String, Map<String, Object>> taskResultList,
            RequestManager requestManager,
            ArrayList<Map<String, Object>> failedTaskList,
            TaskExecutorProvider taskExecutorProvider,
            Map<String, HiBAService> serviceList,
            Map<String, Object> localResource,
            AtomicInteger distributeNodes,
            ServiceProvider serviceProvider,
            ResourceProvider resourceProvider,
            ResponseOutputter responseOutputter,
            NodeDisconnectHandler nodeDisconnectHandler) {

        logger.atDebug()
                .addKeyValue("network", network != null ? network.getClass().getSimpleName() : "NULL")
                .log("DistributionThreadExecutor: Initializing");
        if (network != null) {
            logger.atDebug()
                    .addKeyValue("clientCount", network.getClients().size())
                    .log("DistributionThreadExecutor: Network has clients");
        }

        this.network = network;
        this.requestQueue = requestQueue;
        this.resourceList = resourceList;
        this.taskDistributeList = taskDistributeList;
        this.taskResultList = taskResultList;
        this.requestManager = requestManager;
        this.failedTaskList = failedTaskList;
        this.taskExecutorProvider = taskExecutorProvider;
        this.serviceList = serviceList;
        this.localResource = localResource;
        this.distributeNodes = distributeNodes;
        this.serviceProvider = serviceProvider;
        this.resourceProvider = resourceProvider;
        this.responseOutputter = responseOutputter;
        this.nodeDisconnectHandler = nodeDisconnectHandler;
    }

    @Override
    public void run() {
        logger.atDebug().log("Distribute thread started");
        while (true) {
            try {
                logger.atDebug().log("Waiting to take request from queue");
                Map<String, Object> requestMap = requestQueue.take();

                // Get requestId - guaranteed non-null from HTTP layer
                // RequestId requestId = RequestId.of((String) requestMap.get("requestId"));
                RequestId requestId = (RequestId) requestMap.get("requestId");

                logger.atDebug()
                        .addKeyValue("requestId", requestId)
                        .addKeyValue("requestMap", requestMap)
                        .log("Took request from queue");
                processRequest(requestMap);

            } catch (InterruptedException e) {
                // 和上層 broker 的連線斷掉時會中斷這條執行緒：放棄目前這個請求，但執行緒要繼續處理之後的請求。
                // 以前直接結束，之後排進佇列的請求永遠不會被處理（請求端只看到 RequestFinishMessage 逾時）
                logger.atWarn().log("Distribute thread interrupted; current request aborted, waiting for the next one");
                Thread.interrupted(); // 清掉中斷旗標，避免下一次 take() 立刻又被中斷
            } catch (Exception e) {
                logger.atError().setCause(e).log("Uncaught exception in distribute thread loop");
                e.printStackTrace();
            }
        }
    }

    private void processRequest(Map<String, Object> requestMap) throws Exception {
        TaskRequest request = TaskDataAdapter.mapToTaskRequest(requestMap);
        String serviceName = request.getServiceName();
        String requestName = request.getRequestName();
        RequestId requestId = request.getRequestId();
        logger.atDebug()
                .addKeyValue("requestId", requestId)
                .addKeyValue("requestName", requestName)
                .addKeyValue("serviceName", serviceName)
                .log("Processing request");

        String trackId = String.valueOf(requestId);
        TaskTracker tracker = TaskTracker.get();

        // 上一個請求裡斷線節點留下的任務不能帶進這個請求（以前會被當成這個請求第一輪的工作）
        synchronized (failedTaskList) {
            failedTaskList.clear();
        }
        reassignTask = false;

        if (tracker.consumeCancel(trackId)) {
            logger.atWarn().addKeyValue("requestId", requestId).log("Request cancelled while queued; skipped");
            failRequest(requestId, "Cancelled before start");
            tracker.record(trackId, requestName, serviceName, TaskTracker.State.CANCELLED, "Cancelled while queued");
            return;
        }

        if (network.getClients().isEmpty()) {
            handleNoClients(requestId);
            tracker.record(trackId, requestName, serviceName, TaskTracker.State.FAILED, "No connected nodes");
            return;
        }

        HiBAService service = serviceProvider.getService(serviceName);
        if (service == null) {
            logger.atError()
                    .addKeyValue("requestId", requestId)
                    .addKeyValue("serviceName", serviceName)
                    .log("Service not found");
            failRequest(requestId, "Service not found: " + serviceName);
            tracker.record(trackId, requestName, serviceName, TaskTracker.State.FAILED, "Service not found");
            return;
        }

        tracker.begin(trackId, requestName, serviceName, TaskTimeouts.get().timeoutMs(serviceName));
        outcome = TaskTracker.State.DONE;
        outcomeNote = null;
        try {
            distributeAndExecute(request, service);
        } catch (Exception e) {
            outcome = TaskTracker.State.FAILED;
            outcomeNote = e.toString();
            throw e;
        } finally {
            tracker.finish(trackId, outcome, outcomeNote);
        }
    }

    private void handleNoClients(RequestId requestId) {
        logger.atDebug().addKeyValue("requestId", requestId).log("No clients connected");
        logger.atDebug()
                .addKeyValue("requestId", requestId)
                .addKeyValue("availableKeys", requestManager.getActiveRequestIds())
                .log("Checking requestManager for waiting channel");

        RequestContext ctx = requestManager.getRequest(requestId);
        Channel waitingChannel = ctx != null ? ctx.originChannel : null;

        logger.atDebug()
                .addKeyValue("requestId", requestId)
                .addKeyValue("waitingChannel", waitingChannel)
                .log("Found waiting channel");

        if (waitingChannel != null) {
            logger.atDebug().addKeyValue("requestId", requestId).log("Sending empty RequestFinishMessage to waiter");
            waitingChannel.writeAndFlush(new RequestFinishMessage(new HashMap<>()));
            requestManager.removeRequest(requestId);
            logger.atDebug().addKeyValue("requestId", requestId).log("Removed waiter");
        } else {
            logger.atWarn()
                    .addKeyValue("requestId", requestId)
                    .addKeyValue("availableKeys", requestManager.getActiveRequestIds())
                    .log("No waiting channel found");
        }
    }

    /** 不分派就結束的請求：直接回失敗給請求端 */
    private void failRequest(RequestId requestId, String message) {
        if (requestManager.hasRequest(requestId)) {
            RequestContext ctx = requestManager.getRequest(requestId);
            if (ctx != null && ctx.originChannel != null) {
                Map<String, Object> failedResult = new HashMap<>();
                failedResult.put("error", message);
                failedResult.put("success", false);
                ctx.originChannel.writeAndFlush(new RequestFinishMessage(failedResult));
                requestManager.removeRequest(requestId);
            }
        }
    }

    private void distributeAndExecute(final TaskRequest request, final HiBAService service) throws Exception {
        final String requestName = request.getRequestName();
        final String serviceName = request.getServiceName();
        final RequestId requestId = request.getRequestId();

        AtomicInteger requestDistributeTier = new AtomicInteger(0);
        Object initiator = request.getTaskSpecificData() == null
                ? null
                : request.getTaskSpecificData().get(InitiatorStamp.KEY);
        InitiatorStamp stamp = InitiatorStamp.fromObject(initiator);
        if (stamp != null) {
            TaskTracker.get().initiator(String.valueOf(requestId), stamp.describe());
        }

        if (request.hasBrokerRoute()) {
            requestDistributeTier.set(request.getTier() + 1);
        }
        logger.atInfo()
                .addKeyValue("requestId", requestId)
                .addKeyValue("tier", requestDistributeTier.get())
                .log("Get tier");
        logger.atDebug()
                .addKeyValue("requestId", requestId)
                .addKeyValue("requestName", requestName)
                .log("Initializing distributor");

        distributor = service.getDistributor();
        distributor.setBrokerTier(requestDistributeTier.get());
        distributor.setTaskRequest(request);
        distributor.setRequestID(requestId);
        distributor.initial();
        logger.atDebug()
                .addKeyValue("requestId", requestId)
                .addKeyValue("requestName", requestName)
                .log("Distributor initialized");

        do {
            logger.atInfo().addKeyValue("requestId", requestId).log("Start distribute");
            logger.atDebug()
                    .addKeyValue("requestId", requestId)
                    .addKeyValue("requestName", requestName)
                    .addKeyValue("hasMoreRound", distributor.hasMoreRound())
                    .addKeyValue("reassignTask", reassignTask)
                    .log("Starting distribution loop");

            if (!failedTaskList.isEmpty()) {
                logger.atInfo()
                        .addKeyValue("requestId", requestId)
                        .addKeyValue("taskDetails", failedTaskList.getFirst())
                        .log("Reassigning failed task");
                logger.atDebug()
                        .addKeyValue("requestId", requestId)
                        .addKeyValue("failedTask", failedTaskList.getFirst())
                        .addKeyValue("requestName", requestName)
                        .log("Reassigning failed task details");
                distributor.setWorkInformation(failedTaskList.getFirst());
                failedTaskList.removeFirst();
            }

            if (failedTaskList.isEmpty()) {
                reassignTask = false;
            }

            boolean distributeFinish = false;
            distributeNodes.set(0);
            distributor.setClientSize(network.getClients().size());
            Iterator<Channel> nodesNameIterator = network.getClients().keySet().iterator();
            logger.atDebug()
                    .addKeyValue("requestId", requestId)
                    .addKeyValue("clientCount", network.getClients().size())
                    .addKeyValue("requestName", requestName)
                    .log("Iterating through client channels for distribution");

            while (nodesNameIterator.hasNext() && !distributeFinish) {
                Channel clientChannel = nodesNameIterator.next();
                try {
                    String nodeName = network.getClients().get(clientChannel).getKey();
                    Map<String, Object> nodeResource = resourceList.get(nodeName);
                    logger.atDebug()
                            .addKeyValue("requestId", requestId)
                            .addKeyValue("nodeName", nodeName)
                            .addKeyValue("requestName", requestName)
                            .log("Mapping task for node");

                    TaskAssignment nodeTask = distributor.mappingTask(
                            nodeName, nodeResource, clientChannel, resourceProvider.getAllResource());

                    if (nodeTask != null) {
                        nodeTask.setRequestName(requestName);
                        nodeTask.setServiceName(serviceName);
                        nodeTask.setTier(requestDistributeTier.get());

                        logger.atInfo()
                                .addKeyValue("requestId", requestId)
                                .addKeyValue("nodeName", nodeName)
                                .addKeyValue("nodeTask", nodeTask)
                                .log("Task distributed to node");
                        logger.atDebug()
                                .addKeyValue("requestId", requestId)
                                .addKeyValue("nodeName", nodeName)
                                .addKeyValue("task", nodeTask)
                                .addKeyValue("requestName", requestName)
                                .log("Task mapped for node");

                        if (nodeTask.isDistributeFinish()) {
                            distributeFinish = true;
                            logger.atDebug()
                                    .addKeyValue("requestId", requestId)
                                    .addKeyValue("requestName", requestName)
                                    .log("Distribution finished for this round");
                        }

                        Map<String, Object> taskMap = TaskDataAdapter.taskAssignmentToMap(nodeTask);
                        if (nodeTask.isDistributeFinish()) {
                            taskMap.remove("distributeFinish");
                        }

                        taskDistributeList.put(nodeName, taskMap);
                        distributeNodes.addAndGet(1);
                        logger.atDebug()
                                .addKeyValue("requestId", requestId)
                                .addKeyValue("nodeName", nodeName)
                                .addKeyValue("taskMap", taskMap)
                                .addKeyValue("requestName", requestName)
                                .log("Sending TaskStartMessage to node");
                        // M1 第二版：發起憑據跟著任務走（授權憑證的 taskDigest 會涵蓋它；下層 broker 再分派時沿用）
                        if (initiator != null) {
                            taskMap.put(InitiatorStamp.KEY, initiator);
                        }
                        // M1：附上多個 Validator 簽署的授權憑證（mode=off 時不做事）；簽章數與拒絕聲明記在任務紀錄
                        String trackId = String.valueOf(requestId);
                        AuthorizationService auth = AuthorizationService.get();
                        if (auth.isEnabled()) {
                            TaskTracker.get().state(trackId, TaskTracker.State.AUTHORIZING);
                        }
                        AuthorizationService.AttachResult ar =
                                auth.attach(taskMap, nodeName, requestId, requestName, serviceName);
                        if (auth.isEnabled()) {
                            TaskTracker.get().authorization(trackId, nodeName, ar.toJson());
                            TaskTracker.get().state(trackId, TaskTracker.State.DISTRIBUTING);
                        }
                        clientChannel.writeAndFlush(new TaskStartMessage(requestName, requestId, taskMap));
                        TaskTracker.get().assigned(String.valueOf(requestId), nodeName);
                    } else {
                        logger.atDebug()
                                .addKeyValue("requestId", requestId)
                                .addKeyValue("nodeName", nodeName)
                                .addKeyValue("requestName", requestName)
                                .log("No task mapped for node");
                    }
                } catch (Exception e) {
                    logger.atError()
                            .addKeyValue("requestId", requestId)
                            .addKeyValue("requestName", requestName)
                            .setCause(e)
                            .log("Exception during task distribution to node");
                }
            }

            if (!distributeFinish) {
                handleLocalTask(service, requestName, serviceName, requestDistributeTier.get());
            }

            if (taskDistributeList.isEmpty()) {
                logger.atWarn()
                        .addKeyValue("requestId", requestId)
                        .addKeyValue("requestName", requestName)
                        .log("Task distribution list is empty after mapping");
            } else {
                logger.atInfo()
                        .addKeyValue("requestId", requestId)
                        .addKeyValue("nodeCount", distributeNodes.get())
                        .log("Task distributed to nodes");
                logger.atDebug()
                        .addKeyValue("requestId", requestId)
                        .addKeyValue("nodeCount", distributeNodes.get())
                        .addKeyValue("requestName", requestName)
                        .log("Task distributed to nodes details");
            }

            String stop = waitForTaskResults(requestId, requestName, serviceName);
            if (STOP_TIMEOUT.equals(stop)) {
                outcome = TaskTracker.State.TIMEOUT;
                outcomeNote = "Some nodes did not reply in time";
            } else if (STOP_CANCELLED.equals(stop)) {
                outcome = TaskTracker.State.CANCELLED;
                outcomeNote = "Cancelled";
            }
            TaskTracker.get().state(String.valueOf(requestId), TaskTracker.State.MERGING);

            logger.atInfo().addKeyValue("requestId", requestId).log("Merge node execution results");
            logger.atDebug()
                    .addKeyValue("requestId", requestId)
                    .addKeyValue("requestName", requestName)
                    .log("All task results received. Merging");
            taskResultList.forEach((name, result) -> {
                logger.atInfo()
                        .addKeyValue("requestId", requestId)
                        .addKeyValue("nodeName", name)
                        .addKeyValue("result", result)
                        .log("Node result");
            });

            distributor.merge(taskResultList);
            logger.atDebug()
                    .addKeyValue("requestId", requestId)
                    .addKeyValue("requestName", requestName)
                    .log("Results merged. Clearing task lists");
            taskDistributeList.clear();
            taskResultList.clear();

            if (STOP_CANCELLED.equals(stop)) {
                logger.atWarn().addKeyValue("requestId", requestId).log("Request cancelled; no further rounds");
                break;
            }
        } while (distributor.hasMoreRound() || reassignTask);

        logger.atDebug()
                .addKeyValue("requestId", requestId)
                .addKeyValue("requestName", requestName)
                .log("Distribution loop finished");

        handleTaskForwardingAndResult(requestId, requestDistributeTier);
    }

    private void handleLocalTask(HiBAService service, String requestName, String serviceName, int tier)
            throws Exception {
        RequestId requestId = distributor.getTaskRequest().getRequestId();
        logger.atDebug()
                .addKeyValue("requestId", requestId)
                .addKeyValue("requestName", requestName)
                .log("Mapping local task");
        TaskAssignment localTask = distributor.mappingLocalTask(localResource, resourceProvider.getAllResource());
        logger.atInfo().addKeyValue("requestId", requestId).log("End distribute");

        if (localTask != null) {
            localTask.setRequestName(requestName);
            localTask.setServiceName(serviceName);
            localTask.setNodeName("localhost");
            localTask.setTier(tier);
            logger.atDebug()
                    .addKeyValue("requestId", requestId)
                    .addKeyValue("localTask", localTask)
                    .addKeyValue("requestName", requestName)
                    .log("Local task mapped");

            Executor executor = service.getExecutor();
            Map<String, Object> localTaskCompatMap = TaskDataAdapter.taskAssignmentToMap(localTask);

            // broker 自己執行也要授權（localExecution）：和派給別台一樣附發起憑據、收集 Validator 簽章，再自己驗證。
            // 以前這條路完全不檢查，broker 上的資源與服務會繞過發起者角色、Validator 共識與政策等級
            TaskRequest req = distributor.getTaskRequest();
            Object initiator = req.getTaskSpecificData() == null
                    ? null
                    : req.getTaskSpecificData().get(InitiatorStamp.KEY);
            if (initiator != null) {
                localTaskCompatMap.put(InitiatorStamp.KEY, initiator);
            }
            String trackId = String.valueOf(requestId);
            AuthorizationService auth = AuthorizationService.get();
            if (auth.isEnabled()) {
                TaskTracker.get().state(trackId, TaskTracker.State.AUTHORIZING);
            }
            AuthorizationService.LocalCheck lc = auth.authorizeLocal(localTaskCompatMap, requestId, requestName, serviceName);
            if (lc.attach() != null) {
                TaskTracker.get().authorization(trackId, HiBAInitial.nodeName, lc.attach().toJson());
            }
            if (auth.isEnabled()) {
                TaskTracker.get().state(trackId, TaskTracker.State.DISTRIBUTING);
            }

            executor.setTier(tier);
            executor.setTaskInformation(localTaskCompatMap);

            logger.atInfo()
                    .addKeyValue("requestId", requestId)
                    .addKeyValue("localTask", localTask)
                    .log("Local task distributed");
            taskDistributeList.put(HiBAInitial.nodeName, localTaskCompatMap);
            TaskTracker.get().assigned(String.valueOf(requestId), HiBAInitial.nodeName);
            logger.atDebug()
                    .addKeyValue("requestId", requestId)
                    .addKeyValue("requestName", requestName)
                    .log("Submitting local task for execution");

            // Capture requestId before submitting to taskExecutor
            RequestId requestIdForTask = localTask.getRequestId();

            if (!lc.run()) {
                String localId = requestIdForTask == null ? String.valueOf(requestId) : requestIdForTask.toString();
                Map<String, Object> refused = TaskFailure.of(requestName, localId, serviceName, HiBAInitial.nodeName,
                        "Unauthorized: " + lc.reason(), "authorizationRejected");
                if (TaskTracker.get().acceptResult(HiBAInitial.nodeName, localId, false)) {
                    taskResultList.put(HiBAInitial.nodeName, refused);
                }
                return;
            }

            ExecutorService currentExecutor = taskExecutorProvider.getTaskExecutor();
            if (currentExecutor.isShutdown() || currentExecutor.isTerminated()) {
                logger.atWarn()
                        .addKeyValue("requestId", requestIdForTask)
                        .log("TaskExecutor is shutdown, cannot submit local task");
                return;
            }
            currentExecutor.submit(() -> {
                logger.atDebug()
                        .addKeyValue("requestId", requestIdForTask)
                        .addKeyValue("requestName", requestName)
                        .log("Local task execution started");
                String localId = requestIdForTask == null ? String.valueOf(requestId) : requestIdForTask.toString();
                Map<String, Object> localResult;
                try {
                    localResult = executor.brokerExecute(localTaskCompatMap);
                    if (localResult == null) {
                        localResult = TaskFailure.of(requestName, localId, serviceName, HiBAInitial.nodeName,
                                "Local executor returned no result", "executionFailed");
                    }
                } catch (Throwable e) {
                    logger.atError().addKeyValue("requestId", requestIdForTask).setCause(e).log("Local task failed");
                    localResult = TaskFailure.of(requestName, localId, serviceName, HiBAInitial.nodeName,
                            "Local task failed: " + e, "executionFailed");
                }
                boolean ok = !Boolean.FALSE.equals(localResult.get("success"));
                if (!TaskTracker.get().acceptResult(HiBAInitial.nodeName, localId, ok)) {
                    logger.atWarn()
                            .addKeyValue("requestId", requestIdForTask)
                            .log("Dropped late local task result (request already timed out, cancelled or finished)");
                    return;
                }
                taskResultList.put(HiBAInitial.nodeName, localResult);
                logger.atInfo().addKeyValue("requestId", requestIdForTask).log("Local task execution ended");
                logger.atDebug()
                        .addKeyValue("requestId", requestIdForTask)
                        .addKeyValue("result", localResult)
                        .addKeyValue("requestName", requestName)
                        .log("Local task execution finished");
            });
        } else {
            logger.atDebug()
                    .addKeyValue("requestId", requestId)
                    .addKeyValue("requestName", requestName)
                    .log("No local task mapped");
        }
    }

    static final String STOP_TIMEOUT = "timeout";
    static final String STOP_CANCELLED = "cancelled";
    static final long POLL_MS = 1000;

    @FunctionalInterface
    interface Sleeper {
        void sleep(long ms) throws InterruptedException;
    }

    /**
     * 等這一輪的結果。以前沒有時限：節點在線但不回 TaskFinishMessage，broker 就永遠卡在這裡，
     * 之後的請求全部排隊（佇列滿 10 個後新的請求直接被拒）。
     *
     * @return null（都回來了）、{@link #STOP_TIMEOUT} 或 {@link #STOP_CANCELLED}；沒回來的節點已填入失敗結果
     */
    private String waitForTaskResults(RequestId requestId, String requestName, String serviceName)
            throws InterruptedException {
        String trackId = String.valueOf(requestId);
        long timeoutMs = TaskTimeouts.get().timeoutMs(serviceName);
        long deadline = timeoutMs > 0 ? System.currentTimeMillis() + timeoutMs : 0;
        TaskTracker.get().roundDeadline(trackId, deadline);
        logger.atInfo()
                .addKeyValue("requestId", requestId)
                .addKeyValue("distributed", taskDistributeList.size())
                .addKeyValue("results", taskResultList.size())
                .addKeyValue("timeoutSec", timeoutMs / 1000)
                .log("Waiting for task results");

        String stop = awaitResults(
                taskDistributeList::size,
                taskResultList::size,
                deadline,
                () -> TaskTracker.get().isCancelRequested(trackId),
                () -> checkDisconnectedNodes(requestId),
                System::currentTimeMillis,
                Thread::sleep);
        if (stop == null) {
            return null;
        }

        boolean cancelled = STOP_CANCELLED.equals(stop);
        String reason = cancelled
                ? "Cancelled by request"
                : "Timed out after " + (timeoutMs / 1000) + " s (node did not reply)";
        String flag = cancelled ? "cancelled" : "timedOut";
        for (String node : new ArrayList<>(taskDistributeList.keySet())) {
            if (!taskResultList.containsKey(node)) {
                TaskTracker.get().nodeOutcome(trackId, node, stop);
                taskResultList.putIfAbsent(
                        node, TaskFailure.of(requestName, trackId, serviceName, node, reason, flag));
                logger.atWarn()
                        .addKeyValue("requestId", requestId)
                        .addKeyValue("nodeName", node)
                        .log(cancelled
                                ? "Request cancelled; node result recorded as cancelled"
                                : "Node did not reply in time; recorded as failed (" + reason + ")");
            }
        }
        return stop;
    }

    private void checkDisconnectedNodes(RequestId requestId) {
        ArrayList<String> taskDistributeNodeNames = new ArrayList<>(taskDistributeList.keySet());
        ArrayList<String> nowAliveNodeNames = network.getClients().values().stream()
                .map(Entry::getKey)
                .collect(Collectors.toCollection(ArrayList::new));
        nowAliveNodeNames.add(HiBAInitial.nodeName);

        taskDistributeNodeNames.removeAll(nowAliveNodeNames);

        if (!taskDistributeNodeNames.isEmpty()) {
            logger.atWarn()
                    .addKeyValue("requestId", requestId)
                    .addKeyValue("disconnectedNodes", taskDistributeNodeNames)
                    .log("Nodes disconnected during computation");
            for (String name : taskDistributeNodeNames) {
                nodeDisconnectHandler.handleNodeDisconnect(name);
            }
        }
    }

    /**
     * 等到結果數量追上分派數量，或時間到（deadline 0 表示不限時）、或被取消。
     *
     * @param eachPoll 每次檢查前執行（偵測斷線的節點，會讓分派數量變少）
     */
    static String awaitResults(
            IntSupplier distributed,
            IntSupplier results,
            long deadline,
            BooleanSupplier cancelled,
            Runnable eachPoll,
            LongSupplier clock,
            Sleeper sleeper)
            throws InterruptedException {
        while (true) {
            eachPoll.run();
            if (distributed.getAsInt() <= results.getAsInt()) {
                return null;
            }
            if (cancelled.getAsBoolean()) {
                return STOP_CANCELLED;
            }
            long now = clock.getAsLong();
            if (deadline > 0 && now >= deadline) {
                return STOP_TIMEOUT;
            }
            long wait = deadline > 0 ? Math.max(1, Math.min(POLL_MS, deadline - now)) : POLL_MS;
            sleeper.sleep(wait);
        }
    }

    /** 遠端請求的等待連線最多等這麼久（見 RequestManager.awaitWaiter） */
    static final long WAITER_GRACE_MS = 5_000;

    private void handleTaskForwardingAndResult(RequestId requestId, AtomicInteger requestDistributeTier) {
        // 任務比請求節點的等待連線先做完時，先等它登記，檔案和結果才送得出去
        try {
            requestManager.awaitWaiter(requestId, WAITER_GRACE_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        // requestId is guaranteed non-null from HTTP layer
        logger.atDebug().addKeyValue("requestId", requestId).log("Handling task forwarding");
        Map<String, Object> result = org.gslab.task.TaskForwardingHandler.handleTaskForwarding(
                distributor,
                requestDistributeTier,
                requestId,
                requestManager.getAllRequestWaiters(),
                requestManager.getAllUpperBrokerWaiters());

        logger.atDebug()
                .addKeyValue("requestId", requestId)
                .addKeyValue("result", result)
                .log("Task forwarding handled");
        logger.atDebug().addKeyValue("requestId", requestId).log("Handling task result");

        org.gslab.task.TaskResultHandler.TaskHandleResult handleResult =
                org.gslab.task.TaskResultHandler.handleTaskResult(
                        result,
                        distributor,
                        requestId,
                        requestDistributeTier.get(),
                        requestManager.getAllRequestWaiters(),
                        requestManager.getAllUpperBrokerWaiters(),
                        network);

        logger.atDebug()
                .addKeyValue("requestId", requestId)
                .addKeyValue("handleResult", handleResult)
                .log("Task result handled");

        if (handleResult == org.gslab.task.TaskResultHandler.TaskHandleResult.CONTINUE) {
            logger.atDebug().addKeyValue("requestId", requestId).log("Continuing to next request processing cycle");
            return;
        }

        String requestName = distributor.getTaskRequest().getRequestName();
        responseOutputter.outputResponse(requestName, requestId, result);

        logger.atInfo().addKeyValue("requestId", requestId).log("Local Request Finish");
        logger.atDebug()
                .addKeyValue("requestId", requestId)
                .addKeyValue("requestName", requestName)
                .log("Local request finished");
    }

    public Distributor getDistributor() {
        return distributor;
    }

    /**
     * 節點在任務進行中斷線（Netty 的 channelInactive，或等待結果時發現它已不在連線清單）。
     * 直接替它填入失敗結果，broker 不用等到逾時；同一個節點只處理一次。
     */
    public synchronized void nodeDisconnected(String nodeName) {
        Map<String, Object> task = taskDistributeList.get(nodeName);
        if (task == null || taskResultList.containsKey(nodeName)) {
            return;
        }
        String trackId = TaskTracker.get().currentRequestId();
        if (trackId == null && task.get("requestId") != null) {
            trackId = String.valueOf(task.get("requestId"));
        }
        Distributor d = distributor;
        if (d != null) {
            try {
                d.handleTaskFail(nodeName, resourceList.get(nodeName), task);
            } catch (RuntimeException e) {
                logger.atWarn().setCause(e).addKeyValue("nodeName", nodeName).log("handleTaskFail failed");
            }
        }
        TaskTracker.get().nodeOutcome(trackId, nodeName, "disconnected");
        taskResultList.putIfAbsent(
                nodeName,
                TaskFailure.of(
                        task.get("requestName") instanceof String rn ? rn : null,
                        trackId,
                        task.get("serviceName") instanceof String sn ? sn : null,
                        nodeName,
                        "Node " + nodeName + " disconnected during the task",
                        "disconnected"));
        synchronized (failedTaskList) {
            failedTaskList.add(task); // 有下一輪的服務可以重新分派
        }
        logger.atWarn()
                .addKeyValue("requestId", trackId)
                .addKeyValue("nodeName", nodeName)
                .log("Node disconnected during the task; recorded as failed");
    }
}
