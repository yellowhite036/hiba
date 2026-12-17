package org.gslab.authorization;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.PublicKey;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.gslab.authorization.AuthorizationCertificate.ValidatorSignature;
import org.gslab.authorization.ValidatorRegistryClient.Validator;
import org.gslab.authorization.ValidatorRegistryClient.ValidatorSet;
import org.gslab.governance.GovernanceConfig;
import org.gslab.sdns.HiBAInitial;
import org.gslab.tpm.TPMService;
import org.gslab.tpm.blockchain.Web3BlockchainService;
import org.json.JSONObject;

/**
 * M1 多 Validator 授權。
 *
 * <pre>
 * Broker（分派任務）  ──AuthSign HTTP──▶  各 Validator：獨立檢查後用 TPM 簽章
 *        │  收集簽章，把憑證放進 TaskStartMessage 任務 Map 的 "authorization"
 *        ▼
 * Worker（執行任務）：自己向鏈上確認 Validator 名單、門檻、每個簽章、任務內容、期限、nonce
 * </pre>
 *
 * Validator 名單在鏈上的 ValidatorRegistry，公鑰沿用 TPMDeviceRegistry；這裡不信任任何中央伺服器。
 * mode=log 時只記錄結果，mode=enforce 時驗證不過就不執行任務。
 */
@Slf4j
public final class AuthorizationService {

    private static final long CLOCK_SKEW_MS = 60_000;
    private static volatile AuthorizationService instance;

    private final AuthorizationConfig config;
    private final Web3BlockchainService chain;
    private final ValidatorRegistryClient registry;
    private final HttpClient http;
    /** worker 端用過的憑證 nonce → 到期時間 */
    private final Map<String, Long> usedNonces = new ConcurrentHashMap<>();
    /** validator 端簽過的憑證 nonce → 到期時間 */
    private final Map<String, Long> signedNonces = new ConcurrentHashMap<>();
    private ValidatorSignServer server;
    /** Validator 簽章前的檢查（{@link #evaluate}） */
    private final List<TaskCheck> checks;
    /** 發起者角色（鏈上 InitiatorRegistry）；沒有設定位址時為 null＝不檢查角色 */
    private volatile InitiatorRoles roles;
    /** 任務安全政策（鏈上 ServicePolicy）；沒有設定位址時為 null。第 2b 階段只記錄「依新規則會不會通過」 */
    private volatile ServicePolicy policy;
    /** 上層 broker 的 EK（非 Validator 節點用來自動決定網域）；測試可替換 */
    Supplier<String> upperBrokerEk = () -> SignRelay.get().upperBrokerEk();
    /** 上次決定的網域與來源（變動時記 log 一次） */
    private volatile String lastDomainNote = "";

    public record Verdict(boolean ok, String reason, int validSignatures, int required) {}

    /**
     * broker 收集簽章的結果。
     *
     * @param attached   憑證是否已放進任務（false：授權關閉、名單或 TPM 不可用）
     * @param signatures 有效的 Validator 簽章數
     * @param majority   是否有任一網域達到過半數（執行節點以自己所屬網域判斷，這裡只是預估）
     * @param summary    各網域簽章數，例如 "default 3/5 (need 3)"
     * @param refusals   驗證過簽章的拒絕聲明
     * @param notes      沒回應、轉送失敗等說明（未簽名，僅供除錯）
     * @param policy     依鏈上 ServicePolicy 的評估（{@link #policyOutcome}）；沒有政策時為 null。目前只記錄，不影響派送
     */
    public record AttachResult(
            boolean attached, int signatures, boolean majority, String summary, List<Refusal> refusals,
            List<String> notes, JSONObject policy) {

        static AttachResult none(String why) {
            return new AttachResult(false, 0, false, why, List.of(), List.of(), null);
        }

        /** 給 /api/tasks 的摘要（拒絕聲明附完整內容與簽章，任何人都能重新驗證） */
        public JSONObject toJson() {
            org.json.JSONArray rs = new org.json.JSONArray();
            for (Refusal r : refusals) {
                rs.put(r.toJson());
            }
            JSONObject o = new JSONObject()
                    .put("attached", attached)
                    .put("signatures", signatures)
                    .put("majority", majority)
                    .put("summary", summary);
            if (!rs.isEmpty()) {
                o.put("refusals", rs);
            }
            if (!notes.isEmpty()) {
                o.put("notes", new org.json.JSONArray(notes));
            }
            if (policy != null) {
                o.put("policy", policy);
            }
            return o;
        }
    }

    /** 直接 HTTP 向一台 Validator 要簽章的回覆 */
    private record Answer(ValidatorSignature signature, Refusal refusal) {
        static final Answer NONE = new Answer(null, null);
    }

    private AuthorizationService(AuthorizationConfig config, Web3BlockchainService chain) {
        this(config, chain, config.isEnabled() ? new ValidatorRegistryClient(chain, config.getValidatorRegistry()) : null);
        GovernanceConfig gov = chain == null ? null : GovernanceConfig.get();
        if (gov != null && gov.rolesEnabled()) {
            this.roles = InitiatorRoles.onChain(chain, gov.getInitiatorRegistry());
        }
        if (gov != null && gov.policyEnabled()) {
            this.policy = ServicePolicy.onChain(chain, gov.getServicePolicy());
        }
    }

    /** 測試用 */
    void setInitiatorRoles(InitiatorRoles roles) {
        this.roles = roles;
    }

    /** 測試用 */
    void setServicePolicy(ServicePolicy policy) {
        this.policy = policy;
    }

    /** 目前的政策（/api/gov 顯示用）；沒有設定或讀不到時為 empty */
    public Optional<ServicePolicy.Snapshot> servicePolicy() {
        ServicePolicy p = policy;
        return p == null ? Optional.empty() : p.current();
    }

    /** 測試用：可換上假的鏈與名單（不啟動簽章服務、不設成全域實例） */
    AuthorizationService(AuthorizationConfig config, Web3BlockchainService chain, ValidatorRegistryClient registry) {
        this.config = config;
        this.chain = chain;
        this.registry = registry;
        this.checks = defaultChecks();
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(config.getSignTimeoutMs()))
                .build();
    }

    /** 啟動時呼叫一次（HiBANetwork 建好 TPMDeviceRegistry 服務之後） */
    public static synchronized void init(Web3BlockchainService chain) {
        if (instance != null) {
            return;
        }
        // 治理合約（提案／投票）與授權無關，有鏈連線就啟用
        org.gslab.governance.GovernanceClient.init(chain);
        AuthorizationConfig cfg = AuthorizationConfig.load("./env.json");
        AuthorizationService s = new AuthorizationService(cfg, chain);
        instance = s;
        if (!cfg.isEnabled()) {
            log.debug("[Auth] Multi-validator authorization is off");
            return;
        }
        log.info("[Auth] Multi-validator authorization enabled: {}", cfg);
        if (s.unrestrictedServices()) {
            log.warn("[Auth] Authorization.allowedServices is empty in enforce mode: this validator signs requests for"
                    + " ANY service. List the services it may approve in env.json (an empty list will mean"
                    + " deny-all once settings are synced with approval, G2)");
        }
        s.server = new ValidatorSignServer(s, cfg.getValidatorPort());
        s.server.start();
    }

    /** 尚未 init 時回傳關閉狀態的實例（不會做任何事） */
    public static AuthorizationService get() {
        AuthorizationService s = instance;
        return s != null ? s : Disabled.INSTANCE;
    }

    private static final class Disabled {
        static final AuthorizationService INSTANCE = new AuthorizationService(AuthorizationConfig.off(), null);
    }

    public AuthorizationConfig.Mode mode() {
        return config.getMode();
    }

    /** enforce 模式下 allowedServices 是空的：任何服務都會簽（之後 G2 改成空＝全部拒絕） */
    boolean unrestrictedServices() {
        return config.getMode() == AuthorizationConfig.Mode.ENFORCE
                && config.getAllowedServices().isEmpty();
    }

    java.util.List<String> allowedServices() {
        return config.getAllowedServices();
    }

    public boolean isEnabled() {
        return config.isEnabled();
    }

    // =====================================================================
    // 發起端：請求要送給 broker 前，用本機 TPM 簽發起憑據
    // =====================================================================

    /**
     * 在請求裡放進發起憑據（{@link InitiatorStamp#KEY}）。只在請求要交給別台處理時呼叫（本機就能處理的不經過其他節點）。
     * 失敗不會丟例外，只是不附憑據（initiatorCheck=enforce 的 Validator 會拒簽）。
     */
    public void stampInitiator(Map<String, Object> request) {
        if (request == null || config.getInitiatorCheck() == AuthorizationConfig.Mode.OFF) {
            return;
        }
        TPMService tpm = HiBAInitial.tpmService;
        if (tpm == null) {
            log.warn("[Auth] No TPM service, request sent without initiator stamp");
            return;
        }
        try {
            InitiatorStamp st = InitiatorStamp.create(
                    tpm.getEKFingerprint(), String.valueOf(HiBAInitial.nodeName), request, System.currentTimeMillis(),
                    tpm::sign);
            request.put(InitiatorStamp.KEY, st.toMap());
            log.info("[Auth] Request {} stamped by initiator {}", st.requestId, st.describe());
        } catch (Exception e) {
            log.warn("[Auth] Cannot sign initiator stamp: {}", e.getMessage());
        }
    }

    /**
     * 發起憑據有什麼問題（Validator 簽章前、執行節點執行前都檢查）。
     *
     * @return null 表示沒問題
     */
    String initiatorProblem(InitiatorStamp st, String requestId, String serviceName) {
        if (st == null) {
            return "no initiator stamp";
        }
        if (!st.requestId.equals(requestId)) {
            return "stamp is for request " + st.requestId + ", not " + requestId;
        }
        if (!st.serviceName.equals(serviceName)) {
            return "stamp is for service " + st.serviceName + ", not " + serviceName;
        }
        long now = System.currentTimeMillis();
        if (st.issuedAt > now + CLOCK_SKEW_MS) {
            return "stamp issuedAt is in the future";
        }
        long age = now - st.issuedAt;
        if (age > config.getInitiatorMaxAgeSeconds() * 1000L) {
            return "stamp too old (" + age / 1000 + " s, max " + config.getInitiatorMaxAgeSeconds() + " s)";
        }
        // 發起設備必須是鏈上登記、未撤銷的設備，且憑據確實是它用 TPM 簽的
        if (!verifySignature(st.initiatorId, st.signingPayload(), st.signature)) {
            return "initiator signature invalid or initiator " + st.describe() + " not registered";
        }
        // 發起者角色：鏈上 InitiatorRegistry 要有這台設備＋這個服務（或 "*"），由 Validator 多數決的治理合約登記
        InitiatorRoles r = roles;
        if (r != null) {
            Optional<Boolean> allowed = r.allowed(st.initiatorId, serviceName);
            if (allowed.isEmpty()) {
                return "cannot confirm the role of initiator " + st.describe() + " (" + r.source() + " unreachable)";
            }
            if (!allowed.get()) {
                return "initiator " + st.describe() + " has no on-chain role for service " + serviceName;
            }
        }
        return null;
    }

    // =====================================================================
    // Broker 端：分派任務前收集簽章
    // =====================================================================

    /**
     * 為送往 targetNode 的任務收集 Validator 簽章，把憑證放進 taskMap 的 "authorization"。
     * 要在 taskMap 最後一次修改之後、送出之前呼叫。失敗不會丟例外，只是不附憑證或簽章不足。
     * 是否執行仍由執行節點自己驗證決定；這裡的結果只用來記錄（{@code /api/tasks}）。
     */
    public AttachResult attach(
            Map<String, Object> taskMap, String targetNode, Object requestId, String requestName, String serviceName) {
        if (!isEnabled() || taskMap == null) {
            return AttachResult.none("authorization off");
        }
        try {
            Optional<ValidatorSet> setOpt = registry.current();
            if (setOpt.isEmpty()) {
                log.warn("[Auth] Validator set unavailable, task for {} sent without authorization", targetNode);
                return AttachResult.none("validator set unavailable");
            }
            ValidatorSet set = setOpt.get();
            TPMService tpm = HiBAInitial.tpmService;
            if (tpm == null) {
                log.warn("[Auth] No TPM service, cannot sign authorization request");
                return AttachResult.none("no TPM");
            }
            long now = System.currentTimeMillis();
            AuthorizationCertificate cert = new AuthorizationCertificate();
            cert.certificateId = UUID.randomUUID().toString();
            cert.requesterId = tpm.getEKFingerprint();
            cert.requesterNode = String.valueOf(HiBAInitial.nodeName);
            cert.targetNode = String.valueOf(targetNode);
            cert.requestId = String.valueOf(requestId);
            cert.requestName = String.valueOf(requestName);
            cert.serviceName = String.valueOf(serviceName);
            cert.taskDigest = AuthorizationCertificate.taskDigest(taskMap);
            cert.initiator = InitiatorStamp.fromObject(taskMap.get(InitiatorStamp.KEY));
            cert.nonce = UUID.randomUUID().toString();
            cert.issuedAt = now;
            cert.expiresAt = now + config.getCertTtlSeconds() * 1000L;
            cert.validatorSetVersion = set.version();
            cert.requiredThreshold = set.threshold();
            byte[] payload = cert.signingPayload();
            cert.requesterSignature = Base64.getEncoder().encodeToString(tpm.sign(payload));

            String body = cert.toRequestJson().toString();
            List<Validator> vs = new ArrayList<>(set.active().values());
            Set<String> seen = new HashSet<>();
            List<String> notes = new ArrayList<>();
            List<Refusal> rawRefusals = new ArrayList<>();
            AuthorizationConfig.Transport transport = config.getSignTransport();

            // 1. 沿 HiBA 既有連線轉送（預設）。每個簽章都要是名單上的 Validator，且能用鏈上公鑰驗證
            if (transport != AuthorizationConfig.Transport.HTTP) {
                SignRelay.Collected c = SignRelay.get().collect(cert.certificateId, body, config.getSignTimeoutMs());
                for (ValidatorSignature sig : c.signatures()) {
                    if (set.contains(sig.validatorId())
                            && !seen.contains(sig.validatorId())
                            && verifySignature(sig.validatorId(), payload, sig.signature())) {
                        seen.add(sig.validatorId());
                        cert.signatures.add(sig);
                    } else if (!set.contains(sig.validatorId()) || !seen.contains(sig.validatorId())) {
                        log.warn("[Auth] Dropped invalid relayed signature claiming validator {}", sig.validatorId());
                    }
                }
                notes.addAll(c.notes());
                rawRefusals.addAll(c.refusals());
            }

            // 2. 直接 HTTP（transport=http，或 both 時補上還缺的 Validator）
            if (transport != AuthorizationConfig.Transport.NETTY) {
                List<CompletableFuture<Answer>> futures = new ArrayList<>();
                for (Validator v : vs) {
                    if (!seen.contains(v.ekFingerprint())) {
                        futures.add(requestSignature(v, body, payload));
                    }
                }
                if (!futures.isEmpty()) {
                    try {
                        CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]))
                                .get(config.getSignTimeoutMs(), TimeUnit.MILLISECONDS);
                    } catch (TimeoutException e) {
                        log.debug("[Auth] Some validators did not answer within {} ms", config.getSignTimeoutMs());
                    }
                    for (CompletableFuture<Answer> f : futures) {
                        if (f.isDone() && !f.isCompletedExceptionally()) {
                            Answer a = f.getNow(Answer.NONE);
                            if (a.signature() != null && seen.add(a.signature().validatorId())) {
                                cert.signatures.add(a.signature());
                            }
                            if (a.refusal() != null) {
                                rawRefusals.add(a.refusal());
                            }
                        }
                    }
                }
            }
            taskMap.put(AuthorizationCertificate.TASK_KEY, cert.toMap());
            List<Refusal> refusals = verifiedRefusals(rawRefusals, cert, set, seen);
            // 各網域收到的有效簽章（執行節點以「自己所屬網域」的過半數判斷）
            Map<String, Integer> byDomain = new java.util.TreeMap<>();
            for (Validator v : vs) {
                byDomain.putIfAbsent(v.domainId(), 0);
            }
            for (ValidatorSignature sig : cert.signatures) {
                byDomain.merge(set.domainOf(sig.validatorId()), 1, Integer::sum);
            }
            StringBuilder summary = new StringBuilder();
            boolean anyMajority = false;
            for (Map.Entry<String, Integer> e : byDomain.entrySet()) {
                int need = set.domainMajority(e.getKey());
                anyMajority |= e.getValue() >= need && need > 0;
                if (summary.length() > 0) {
                    summary.append(", ");
                }
                summary.append(e.getKey())
                        .append(' ')
                        .append(e.getValue())
                        .append('/')
                        .append(set.domainSize(e.getKey()))
                        .append(" (need ")
                        .append(need)
                        .append(')');
            }
            JSONObject policyResult = evaluatePolicy(serviceName, byDomain, set, cert.shortId());
            String refusalNote = refusals.isEmpty()
                    ? ""
                    : " — refused by " + refusals.stream().map(Refusal::describe)
                            .collect(java.util.stream.Collectors.joining("; "));
            if (anyMajority) {
                log.info(
                        "[Auth] Certificate {} for {} ({}): {} (set v{}){}",
                        cert.shortId(), targetNode, serviceName, summary, set.version(), refusalNote);
            } else {
                log.warn(
                        "[Auth] Certificate {} for {} ({}) has no domain majority: {} (set v{}){}{}",
                        cert.shortId(), targetNode, serviceName, summary, set.version(), refusalNote,
                        notes.isEmpty() ? "" : " — " + String.join("; ", notes));
            }
            return new AttachResult(
                    true, cert.signatures.size(), anyMajority, summary.toString(), refusals, notes, policyResult);
        } catch (Exception e) {
            log.warn("[Auth] Failed to build authorization for {}: {}", targetNode, e.getMessage());
            return AttachResult.none("failed: " + e.getMessage());
        }
    }

    /** 查鏈上政策並記錄（第 2b 階段：只記錄，不影響派送）；沒有設定政策時為 null */
    private JSONObject evaluatePolicy(String serviceName, Map<String, Integer> byDomain, ValidatorSet set, String certId) {
        ServicePolicy p = policy;
        if (p == null) {
            return null;
        }
        Optional<ServicePolicy.Snapshot> snap = p.current();
        if (snap.isEmpty()) {
            log.warn("[Policy] Service policy unavailable ({}), cannot rate {}", p.source(), serviceName);
            return new JSONObject().put("outcome", "unavailable").put("mode", "log");
        }
        ServicePolicy.Level lv = snap.get().levelOf(serviceName);
        JSONObject o = policyOutcome(lv, byDomain, set);
        String msg = "[Policy] Certificate {} {} is {} (policy v{}): needs {} signatures{} — has {} → {} (log only)";
        Object[] args = {certId, serviceName, lv.label(), lv.policyVersion(), o.getString("need"),
                lv.rule().reviewers() > 0 ? " + " + lv.rule().reviewers() + " operator approval(s)" : "",
                o.getString("has"), o.getString("outcome")};
        if ("pass".equals(o.getString("outcome"))) {
            log.info(msg, args);
        } else {
            log.warn(msg, args);
        }
        return o;
    }

    /**
     * 依政策的等級規則評估收到的簽章（和執行節點一樣以網域計算；任一網域達到就算）。
     * outcome：pass＝簽章夠且不需人工核准；review＝簽章夠但要等人工核准；insufficient＝簽章不夠。
     */
    static JSONObject policyOutcome(ServicePolicy.Level lv, Map<String, Integer> byDomain, ValidatorSet set) {
        StringBuilder need = new StringBuilder();
        StringBuilder has = new StringBuilder();
        boolean enough = false;
        for (Map.Entry<String, Integer> e : byDomain.entrySet()) {
            int n = set.domainSize(e.getKey());
            int req = lv.rule().required(n);
            enough |= req > 0 && e.getValue() >= req;
            if (need.length() > 0) {
                need.append(", ");
                has.append(", ");
            }
            need.append(e.getKey()).append(' ').append(req).append('/').append(n);
            has.append(e.getKey()).append(' ').append(e.getValue());
        }
        String outcome = !enough ? "insufficient" : lv.rule().reviewers() > 0 ? "review" : "pass";
        return new JSONObject()
                .put("service", lv.service())
                .put("level", lv.level())
                .put("listed", lv.listed())
                .put("policyVersion", lv.policyVersion())
                .put("rule", lv.rule().fraction())
                .put("reviewers", lv.rule().reviewers())
                .put("need", need.toString())
                .put("has", has.toString())
                .put("outcome", outcome)
                .put("mode", "log");
    }

    /**
     * 只留下真的由名單上的 Validator 為「這一張」憑證簽的拒絕聲明（每台一份；同一台同時簽了章的不算拒絕）。
     * 轉送節點捏造或修改的聲明驗不過，會被丟掉。
     */
    List<Refusal> verifiedRefusals(
            List<Refusal> raw, AuthorizationCertificate cert, ValidatorSet set, Set<String> signedBy) {
        List<Refusal> out = new ArrayList<>();
        Set<String> from = new HashSet<>();
        for (Refusal r : raw) {
            boolean ok = r != null
                    && cert.certificateId.equals(r.certificateId)
                    && cert.taskDigest.equals(r.taskDigest)
                    && cert.requestId.equals(r.requestId)
                    && cert.targetNode.equals(r.targetNode)
                    && cert.serviceName.equals(r.serviceName)
                    && set.contains(r.validatorId)
                    && !signedBy.contains(r.validatorId)
                    && verifySignature(r.validatorId, r.signingPayload(), r.signature);
            if (!ok) {
                log.warn("[Auth] Dropped invalid refusal statement claiming validator {}",
                        r == null ? null : r.validatorId);
            } else if (from.add(r.validatorId)) {
                out.add(r);
            }
        }
        return out;
    }

    private CompletableFuture<Answer> requestSignature(Validator v, String body, byte[] payload) {
        if (v.endpoint() == null || v.endpoint().isBlank()) {
            return CompletableFuture.completedFuture(Answer.NONE);
        }
        HttpRequest req;
        try {
            req = HttpRequest.newBuilder(URI.create("http://" + v.endpoint() + ValidatorSignServer.PATH))
                    .timeout(Duration.ofMillis(config.getSignTimeoutMs()))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
        } catch (Exception e) {
            log.warn("[Auth] Bad validator endpoint '{}': {}", v.endpoint(), e.getMessage());
            return CompletableFuture.completedFuture(Answer.NONE);
        }
        return http.sendAsync(req, HttpResponse.BodyHandlers.ofString())
                .handle((resp, err) -> {
                    if (err != null) {
                        log.info("[Auth] Validator {} unreachable: {}", v.endpoint(), rootMessage(err));
                        return Answer.NONE;
                    }
                    try {
                        JSONObject j = new JSONObject(resp.body());
                        if (resp.statusCode() != 200) {
                            log.info("[Auth] Validator {} refused: {}", v.endpoint(), j.optString("error", resp.body()));
                            JSONObject rj = j.optJSONObject("refusal");
                            return rj == null ? Answer.NONE : new Answer(null, Refusal.fromJson(rj));
                        }
                        String id = j.optString("validatorId");
                        String sig = j.optString("signature");
                        // 回應的身分必須是名單上這個 endpoint 對應的 EK，而且簽章要能用鏈上公鑰驗過
                        if (!v.ekFingerprint().equals(id) || !verifySignature(id, payload, sig)) {
                            log.warn("[Auth] Validator {} returned an invalid signature", v.endpoint());
                            return Answer.NONE;
                        }
                        return new Answer(new ValidatorSignature(id, sig), null);
                    } catch (Exception e) {
                        log.info("[Auth] Bad response from validator {}: {}", v.endpoint(), e.getMessage());
                        return Answer.NONE;
                    }
                });
    }

    // =====================================================================
    // Validator 端：獨立檢查後簽章（ValidatorSignServer 呼叫）
    // =====================================================================

    /**
     * 審核一個授權請求：依序執行各項檢查（{@link #checks}），合併成 PASS／REJECT／REVIEW。
     * 遇到 REJECT 就停止（後面的檢查可能要查鏈，沒必要再做）。
     */
    Decision evaluate(AuthorizationCertificate cert, ValidatorSet set) {
        List<Decision> ds = new ArrayList<>();
        for (TaskCheck c : checks) {
            Decision d;
            try {
                d = c.check(cert, set);
            } catch (RuntimeException e) {
                d = Decision.reject("internal", "check failed: " + e.getMessage());
            }
            ds.add(d);
            if (d.outcome() == Decision.Outcome.REJECT) {
                break;
            }
        }
        return Decision.combine(ds);
    }

    /**
     * 加上一項檢查（排在現有檢查之後）。之後的能力、安全檢查模組由這裡掛上。
     */
    public void addCheck(TaskCheck check) {
        checks.add(check);
    }

    /** 現有的檢查（M1 第二版的內容，理由文字不變） */
    private List<TaskCheck> defaultChecks() {
        List<TaskCheck> l = new java.util.concurrent.CopyOnWriteArrayList<>();
        // 名單版本：請求和這台看到的鏈上名單要一致
        l.add((cert, set) -> cert.validatorSetVersion != set.version()
                ? Decision.reject("validatorSet", "validator set version mismatch: request v"
                        + cert.validatorSetVersion + ", current v" + set.version())
                : Decision.pass("validatorSet"));
        // 期限
        l.add((cert, set) -> {
            long now = System.currentTimeMillis();
            if (cert.expiresAt <= now) {
                return Decision.reject("validity", "request already expired");
            }
            if (cert.issuedAt > now + CLOCK_SKEW_MS) {
                return Decision.reject("validity", "issuedAt is in the future");
            }
            if (cert.expiresAt - cert.issuedAt > config.getCertTtlSeconds() * 2000L) {
                return Decision.reject("validity", "validity period too long");
            }
            return Decision.pass("validity");
        });
        l.add((cert, set) -> cert.taskDigest == null || cert.taskDigest.length() != 64
                ? Decision.reject("taskDigest", "missing task digest")
                : Decision.pass("taskDigest"));
        // 這台允許簽的服務（本機設定，只能比鏈上政策嚴）
        l.add((cert, set) -> !config.getAllowedServices().isEmpty()
                        && !config.getAllowedServices().contains(cert.serviceName)
                ? Decision.reject("service", "service '" + cert.serviceName + "' not allowed by this validator")
                : Decision.pass("service"));
        // 提出請求的 Broker 必須是鏈上登記、未撤銷的設備，且請求確實是它用 TPM 簽的
        l.add((cert, set) -> verifySignature(cert.requesterId, cert.signingPayload(), cert.requesterSignature)
                ? Decision.pass("requester")
                : Decision.reject("requester", "requester signature invalid or requester not registered"));
        // 發起者：TPM 發起憑據＋鏈上角色
        l.add((cert, set) -> {
            AuthorizationConfig.Mode ic = config.getInitiatorCheck();
            if (ic == AuthorizationConfig.Mode.OFF) {
                return Decision.pass("initiator");
            }
            String problem = initiatorProblem(cert.initiator, cert.requestId, cert.serviceName);
            if (problem == null) {
                return Decision.pass("initiator", "initiator " + cert.initiator.describe());
            }
            if (ic == AuthorizationConfig.Mode.ENFORCE) {
                return Decision.reject("initiator", "initiator check failed: " + problem);
            }
            log.warn(
                    "[Auth] Initiator check failed for certificate {} (initiatorCheck=log, still signing): {}",
                    cert.shortId(), problem);
            return Decision.pass("initiator", "initiator unverified");
        });
        return l;
    }

    /**
     * @return 簽章（Base64）
     * @throws Rejection 不簽的理由（{@link Rejection#refusal} 是簽過名的拒絕聲明，沒有時為 null）
     */
    String evaluateAndSign(AuthorizationCertificate cert) throws Rejection {
        TPMService tpm = HiBAInitial.tpmService;
        if (tpm == null) {
            throw new Rejection("validator has no TPM");
        }
        String self;
        try {
            self = tpm.getEKFingerprint();
        } catch (Exception e) {
            throw new Rejection("cannot read own EK: " + e.getMessage());
        }
        ValidatorSet set = registry.current().orElseThrow(() -> new Rejection("validator set unavailable"));
        if (!set.contains(self)) {
            throw new Rejection("this node is not an active validator (set v" + set.version() + ")");
        }
        Decision d = evaluate(cert, set);
        if (d.outcome() == Decision.Outcome.REVIEW) {
            // 第 2d 階段才有人工核准流程；在那之前需要核准的任務一律不簽
            d = Decision.reject(d.check(), "needs operator review (not supported yet): " + d.reason());
        }
        if (d.outcome() == Decision.Outcome.REJECT) {
            throw refuse(cert, self, tpm, d);
        }
        purge(signedNonces);
        if (signedNonces.putIfAbsent(cert.nonce, cert.expiresAt + CLOCK_SKEW_MS) != null) {
            throw new Rejection("nonce already signed (replay)"); // 重放：不再簽任何東西
        }
        try {
            String sig = Base64.getEncoder().encodeToString(tpm.sign(cert.signingPayload()));
            log.info(
                    "[Auth] Signed certificate {} from {} for {} ({}){}",
                    cert.shortId(), cert.requesterNode, cert.targetNode, cert.serviceName,
                    d.reason().isEmpty() ? "" : ", " + d.reason());
            return sig;
        } catch (Exception e) {
            signedNonces.remove(cert.nonce);
            throw new Rejection("TPM signing failed: " + e.getMessage());
        }
    }

    /**
     * 不簽：附上 TPM 簽名的拒絕聲明。提出者的簽章不正確（或就是 "requester" 檢查不過）時不簽聲明，
     * 免得任何人都能讓這台的 TPM 簽東西。
     */
    private Rejection refuse(AuthorizationCertificate cert, String self, TPMService tpm, Decision d) {
        Refusal refusal = null;
        boolean authenticRequest = !"requester".equals(d.check())
                && verifySignature(cert.requesterId, cert.signingPayload(), cert.requesterSignature);
        if (authenticRequest) {
            try {
                refusal = Refusal.create(
                        cert, self, String.valueOf(HiBAInitial.nodeName), d, System.currentTimeMillis(), tpm::sign);
            } catch (Exception e) {
                log.warn("[Auth] Cannot sign refusal statement: {}", e.getMessage());
            }
        }
        return new Rejection(d.reason(), d.check(), refusal);
    }

    String selfIdOrEmpty() {
        try {
            return HiBAInitial.tpmService != null ? HiBAInitial.tpmService.getEKFingerprint() : "";
        } catch (Exception e) {
            return "";
        }
    }

    static final class Rejection extends Exception {
        final String check;
        /** 簽過名的拒絕聲明；沒有時為 null */
        final transient Refusal refusal;

        Rejection(String reason) {
            this(reason, "", null);
        }

        Rejection(String reason, String check, Refusal refusal) {
            super(reason);
            this.check = check;
            this.refusal = refusal;
        }
    }

    // =====================================================================
    // Worker 端：執行前自行驗證
    // =====================================================================

    // =====================================================================
    // broker 自己執行的任務（localExecution）
    // =====================================================================

    /**
     * broker 分給自己的任務的授權結果。
     *
     * @param run     要不要執行
     * @param reason  驗證結果的說明（不執行時就是拒絕理由）
     * @param attach  收集簽章的結果（給 /api/tasks）；沒有檢查時為 null
     */
    public record LocalCheck(boolean run, String reason, AttachResult attach) {}

    /**
     * broker 自己執行的任務以前不經過網路、完全不檢查授權：發起者角色、Validator 共識、政策等級都會被繞過。
     * 現在和派給別台一樣：替自己收集 Validator 簽章（{@link #attach}），再像執行節點一樣自己驗證（{@link #verify}）。
     * 要在 taskMap 最後一次修改（含發起憑據）之後呼叫；憑證會放進 taskMap。
     */
    public LocalCheck authorizeLocal(Map<String, Object> taskMap, Object requestId, String requestName, String serviceName) {
        AuthorizationConfig.Mode m = config.getLocalExecution();
        if (!isEnabled() || m == AuthorizationConfig.Mode.OFF) {
            return new LocalCheck(true, "localExecution off", null);
        }
        String self = String.valueOf(HiBAInitial.nodeName);
        AttachResult ar = attach(taskMap, self, requestId, requestName, serviceName);
        Verdict v = verify(taskMap);
        boolean run = shouldRunLocal(m, v.ok());
        if (v.ok()) {
            log.info("[Auth] Local task {} {} authorized: {} valid validator signatures (need {}), {}",
                    requestId, serviceName, v.validSignatures(), v.required(), v.reason());
        } else if (run) {
            log.warn("[Auth] Local task {} {} would be rejected (localExecution=log, still executing): {}",
                    requestId, serviceName, v.reason());
        } else {
            log.error("[Auth] Local task {} {} REJECTED (localExecution=enforce, not executing): {}",
                    requestId, serviceName, v.reason());
        }
        return new LocalCheck(run, v.reason(), ar);
    }

    /** enforce 時驗證不過就不執行；off、log 一律執行 */
    static boolean shouldRunLocal(AuthorizationConfig.Mode mode, boolean verified) {
        return verified || mode != AuthorizationConfig.Mode.ENFORCE;
    }

    /**
     * 發起節點自己就能處理、不經過任何 broker 的請求（例：205 讀自己的 WMS）：目前不檢查，只記錄政策等級。
     * HTTP 入口只接受本機連線，能發起的只有這台上的程式；L2、L3 之後要在第 2d 階段的本機核准流程處理。
     */
    public void noteInitiatorLocal(Object requestId, String serviceName) {
        if (!isEnabled()) {
            return;
        }
        ServicePolicy p = policy;
        Optional<ServicePolicy.Snapshot> snap = p == null ? Optional.empty() : p.current();
        if (snap.isEmpty()) {
            log.info("[Auth] Request {} {} runs on this node only (no broker, no validator authorization)",
                    requestId, serviceName);
            return;
        }
        ServicePolicy.Level lv = snap.get().levelOf(serviceName);
        String msg = "[Auth] Request {} {} is {} (policy v{}) and runs on this node only "
                + "(no broker, no validator authorization){}";
        Object[] args = {requestId, serviceName, lv.label(), lv.policyVersion(),
                lv.level() >= 2 ? " — L2/L3 will need local approval (stage 2d)" : ""};
        if (lv.level() >= 2) {
            log.warn(msg, args);
        } else {
            log.info(msg, args);
        }
    }

    /** 驗證任務 Map 裡的授權憑證（mode=off 時一律通過） */
    public Verdict verify(Map<String, Object> taskMap) {
        if (!isEnabled()) {
            return new Verdict(true, "authorization off", 0, 0);
        }
        Object raw = taskMap == null ? null : taskMap.get(AuthorizationCertificate.TASK_KEY);
        if (!(raw instanceof Map<?, ?> m)) {
            return new Verdict(false, "no authorization certificate", 0, 0);
        }
        AuthorizationCertificate cert = AuthorizationCertificate.fromMap(m);
        Optional<ValidatorSet> setOpt = registry.current();
        if (setOpt.isEmpty()) {
            return new Verdict(false, "validator set unavailable", 0, 0);
        }
        ValidatorSet set = setOpt.get();
        // 門檻以「這個節點所屬網域」計算：該網域 Active Validator 的過半數。
        // 斷線的 Validator 仍算在名單內（不能因為收不到回應就降低門檻）；計畫性離線請用 suspend。
        String domain = targetDomain(set);
        int required = domain != null ? set.domainMajority(domain) : set.threshold();
        String scope = domain != null ? " in " + domain : "";
        if (required <= 0) {
            return new Verdict(false, "no active validators" + scope + " on chain", 0, 0);
        }
        String self = String.valueOf(HiBAInitial.nodeName);
        if (!self.equals(cert.targetNode)) {
            return new Verdict(false, "certificate is for " + cert.targetNode + ", not " + self, 0, required);
        }
        long now = System.currentTimeMillis();
        if (now > cert.expiresAt + CLOCK_SKEW_MS) {
            return new Verdict(false, "certificate expired", 0, required);
        }
        if (cert.issuedAt > now + CLOCK_SKEW_MS) {
            return new Verdict(false, "certificate issuedAt is in the future", 0, required);
        }
        if (cert.validatorSetVersion != set.version()) {
            return new Verdict(
                    false,
                    "validator set version mismatch: certificate v" + cert.validatorSetVersion + ", current v"
                            + set.version(),
                    0,
                    required);
        }
        if (!AuthorizationCertificate.taskDigest(taskMap).equals(cert.taskDigest)) {
            return new Verdict(false, "task content does not match certificate", 0, required);
        }
        byte[] payload = cert.signingPayload();
        if (!verifySignature(cert.requesterId, payload, cert.requesterSignature)) {
            return new Verdict(false, "requester signature invalid or requester not registered", 0, required);
        }
        String initiatorNote = "";
        AuthorizationConfig.Mode ic = config.getInitiatorCheck();
        if (ic != AuthorizationConfig.Mode.OFF) {
            InitiatorStamp st = InitiatorStamp.fromObject(taskMap.get(InitiatorStamp.KEY));
            String problem = initiatorProblem(st, cert.requestId, cert.serviceName);
            if (problem == null) {
                initiatorNote = ", initiator " + st.describe();
            } else if (ic == AuthorizationConfig.Mode.ENFORCE) {
                return new Verdict(false, "initiator check failed: " + problem, 0, required);
            } else {
                log.warn("[Auth] Initiator check failed (initiatorCheck=log, still executing): {}", problem);
                initiatorNote = ", initiator unverified";
            }
        }
        Set<String> counted = new HashSet<>();
        for (ValidatorSignature s : cert.signatures) {
            if (set.contains(s.validatorId())
                    && (domain == null || domain.equals(set.domainOf(s.validatorId())))
                    && !counted.contains(s.validatorId())
                    && verifySignature(s.validatorId(), payload, s.signature())) {
                counted.add(s.validatorId());
            }
        }
        int valid = counted.size();
        if (valid < required) {
            return new Verdict(
                    false,
                    "only " + valid + " valid validator signatures" + scope + ", need " + required,
                    valid,
                    required);
        }
        purge(usedNonces);
        if (usedNonces.putIfAbsent(cert.nonce, cert.expiresAt + CLOCK_SKEW_MS) != null) {
            return new Verdict(false, "certificate nonce already used (replay)", valid, required);
        }
        return new Verdict(true, "ok (certificate " + cert.shortId() + scope + ")" + initiatorNote, valid, required);
    }

    /**
     * 這個節點所屬的網域，依序：
     * <ol>
     * <li>自己是 Validator：鏈上名單登記的網域</li>
     * <li>不是 Validator：上層 broker 的網域（自動；上層的 EK 由連線的 TPM 簽章得知，網域查鏈上名單）</li>
     * <li>env.json 的 Authorization.domainId（手動指定，只在上面兩種都查不到時使用）</li>
     * </ol>
     * 都沒有時回傳 null（退回全網門檻）。
     */
    String targetDomain(ValidatorSet set) {
        String domain = set.domainOf(selfIdOrEmpty());
        String source = "own validator entry";
        if (isEmpty(domain)) {
            String upper = null;
            try {
                upper = upperBrokerEk.get();
            } catch (RuntimeException e) {
                log.debug("[Auth] Cannot read upper broker EK: {}", e.getMessage());
            }
            domain = set.domainOf(upper);
            source = "upper broker " + (upper == null ? "" : upper.substring(0, Math.min(16, upper.length())) + "…");
        }
        if (isEmpty(domain)) {
            domain = config.getDomainId();
            source = "env.json Authorization.domainId";
        }
        if (isEmpty(domain)) {
            domain = null;
            source = "none, using global threshold";
        }
        String note = domain + " (" + source + ")";
        if (!note.equals(lastDomainNote)) {
            lastDomainNote = note;
            log.info("[Auth] This node's domain: {}", note);
        }
        return domain;
    }

    private static boolean isEmpty(String s) {
        return s == null || s.isEmpty();
    }

    // =====================================================================

    private boolean verifySignature(String ekFingerprint, byte[] payload, String signatureB64) {
        if (ekFingerprint == null || ekFingerprint.isEmpty() || signatureB64 == null || signatureB64.isEmpty()) {
            return false;
        }
        try {
            Optional<PublicKey> pk = chain.getPublicKeyWithCache(ekFingerprint);
            return pk.isPresent()
                    && TPMService.verifyWithJavaCrypto(pk.get(), payload, Base64.getDecoder().decode(signatureB64));
        } catch (Exception e) {
            log.debug("[Auth] Signature check failed for {}: {}", ekFingerprint, e.getMessage());
            return false;
        }
    }

    private static void purge(Map<String, Long> nonces) {
        if (nonces.size() > 1000) {
            long now = System.currentTimeMillis();
            nonces.values().removeIf(exp -> exp < now);
        }
    }

    private static String rootMessage(Throwable t) {
        while (t.getCause() != null) {
            t = t.getCause();
        }
        return t.getClass().getSimpleName() + (t.getMessage() != null ? ": " + t.getMessage() : "");
    }
}
