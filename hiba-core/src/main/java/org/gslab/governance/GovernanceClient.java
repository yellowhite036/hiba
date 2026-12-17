package org.gslab.governance;

import java.math.BigInteger;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.gslab.tpm.blockchain.Web3BlockchainService;
import org.gslab.util.DeviceWallet;
import org.json.JSONArray;
import org.json.JSONObject;
import org.web3j.abi.EventEncoder;
import org.web3j.abi.FunctionEncoder;
import org.web3j.abi.FunctionReturnDecoder;
import org.web3j.abi.TypeReference;
import org.web3j.abi.Utils;
import org.web3j.abi.datatypes.Address;
import org.web3j.abi.datatypes.Bool;
import org.web3j.abi.datatypes.DynamicArray;
import org.web3j.abi.datatypes.DynamicBytes;
import org.web3j.abi.datatypes.Function;
import org.web3j.abi.datatypes.Type;
import org.web3j.abi.datatypes.Utf8String;
import org.web3j.abi.datatypes.generated.Int8;
import org.web3j.abi.datatypes.generated.Uint256;
import org.web3j.abi.datatypes.generated.Uint8;
import org.web3j.crypto.Credentials;
import org.web3j.crypto.Hash;
import org.web3j.protocol.Web3j;
import org.web3j.protocol.core.DefaultBlockParameterName;
import org.web3j.protocol.core.methods.request.Transaction;
import org.web3j.protocol.core.methods.response.EthCall;
import org.web3j.protocol.core.methods.response.EthSendTransaction;
import org.web3j.protocol.core.methods.response.Log;
import org.web3j.protocol.core.methods.response.TransactionReceipt;
import org.web3j.tx.FastRawTransactionManager;
import org.web3j.tx.response.PollingTransactionReceiptProcessor;
import org.web3j.utils.Numeric;

/**
 * 節點這邊的治理合約（HiBAGovernance）操作：讀提案、用這台的設備錢包提案／投票／執行。
 * <p>
 * 投票權在合約裡判斷：錢包要在 DeviceWallets（第一版：FileMetadata）綁定到這台的 EK，且這台是有效的 Validator。
 * 可以提案的對象：InitiatorRegistry（發起者角色）、ValidatorRegistry（暫停／恢復／網域／代表；要先交給治理合約）、
 * DeviceWallets（改綁／解除投票錢包），或任意 {target, data}。
 * 這裡只是幫忙組交易；送出前先模擬（eth_call），失敗時回傳合約的錯誤原因，不會送出注定失敗的交易。
 * </p>
 */
@Slf4j
public class GovernanceClient {

    static final BigInteger GAS_LIMIT = BigInteger.valueOf(3_000_000);
    static final String[] STATUS_NAMES = {"pending", "executed", "rejected", "expired", "stale"};
    static final String GRANT_SIG = "grant(string,string)";
    static final String REVOKE_SIG = "revoke(string,string)";
    static final String SUSPEND_SIG = "suspendValidator(string)";
    static final String RESUME_SIG = "resumeValidator(string)";
    static final String SET_DOMAIN_SIG = "setDomain(string,string)";
    static final String DEFAULT_DOMAIN_SIG = "setDefaultDomain(string)";
    static final String SET_REP_SIG = "setRepresentative(string,bool)";
    static final String REP_ABOVE_SIG = "setRepresentativeAbove(uint256)";
    static final String REBIND_SIG = "rebind(string,address)";
    static final String UNBIND_SIG = "unbind(string)";
    static final String SET_GOVERNANCE_SIG = "setGovernance(address)";
    static final String SET_SERVICES_SIG = "setServices(string[],uint8[])";
    static final String REMOVE_SERVICE_SIG = "removeService(string)";
    static final String SET_RULE_SIG = "setRule(uint8,uint8,uint8,uint8)";
    static final String REVIEW_TIMEOUT_SIG = "setReviewTimeout(uint256)";
    static final String PROPOSED_EVENT = "Proposed(uint256,string,address,string,bool)";
    static final String ACTIONS = "grantInitiator, revokeInitiator, suspendValidator, resumeValidator, setValidatorDomain, "
            + "setDefaultDomain, setRepresentative, setRepresentativeAbove, rebindWallet, unbindWallet, "
            + "setServiceLevel, removeService, setLevelRule, setReviewTimeout";
    /** 名單上的 "*"＝所有鏈上登記、未撤銷的 TPM 設備（與 InitiatorRoles.ALL_DEVICES 相同） */
    static final String ALL = "*";

    /** 給 HTTP 層的結果 */
    public record Reply(int status, JSONObject body) {
        static Reply ok(JSONObject b) {
            return new Reply(200, b);
        }

        static Reply error(int status, String message) {
            return new Reply(status, new JSONObject().put("error", message));
        }
    }

    /** 一個提案要做的呼叫；summary 是預設說明 */
    record Call(String target, String data, String summary) {
    }

    /** 合約拒絕或送不出去（訊息給使用者看） */
    static final class GovException extends Exception {
        GovException(String message) {
            super(message);
        }
    }

    private static volatile GovernanceClient instance;

    private final Web3BlockchainService chain;
    private final GovernanceConfig config;
    private volatile Credentials wallet;
    /** 治理合約的 validators()／wallets()（immutable，查一次就好） */
    private volatile String validatorRegistry;
    private volatile String deviceWallets;

    GovernanceClient(Web3BlockchainService chain, GovernanceConfig config) {
        this.chain = chain;
        this.config = config;
    }

    /** 啟動時呼叫（有鏈連線之後） */
    public static synchronized void init(Web3BlockchainService chain) {
        if (instance != null || chain == null) {
            return;
        }
        GovernanceConfig cfg = GovernanceConfig.get();
        instance = new GovernanceClient(chain, cfg);
        if (cfg.governanceEnabled()) {
            log.info("[Gov] Governance contract {}, InitiatorRegistry {}",
                    cfg.getGovernance(), cfg.rolesEnabled() ? cfg.getInitiatorRegistry() : "(none)");
        }
    }

    /** 還沒 init（沒有鏈連線）時為 null */
    public static GovernanceClient get() {
        return instance;
    }

    // =====================================================================
    // 交易資料
    // =====================================================================

    static String grantData(String ek, String service) {
        return FunctionEncoder.encode(
                new Function("grant", List.of(new Utf8String(ek), new Utf8String(service)), List.of()));
    }

    static String revokeData(String ek, String service) {
        return FunctionEncoder.encode(
                new Function("revoke", List.of(new Utf8String(ek), new Utf8String(service)), List.of()));
    }

    /** 函式選擇子（0x + 8 碼小寫十六進位） */
    static String selector(String signature) {
        return Hash.sha3String(signature).substring(0, 10).toLowerCase();
    }

    @SuppressWarnings("rawtypes")
    static String encode(String name, Type... args) {
        return FunctionEncoder.encode(new Function(name, List.of(args), List.of()));
    }

    private static final TypeReference<Utf8String> STR = new TypeReference<Utf8String>() {};
    private static final TypeReference<Address> ADDRESS = new TypeReference<Address>() {};
    private static final TypeReference<Bool> BOOL = new TypeReference<Bool>() {};
    private static final TypeReference<Uint256> UINT256 = new TypeReference<Uint256>() {};
    private static final TypeReference<Uint8> UINT8 = new TypeReference<Uint8>() {};
    private static final TypeReference<DynamicArray<Utf8String>> STR_ARRAY = new TypeReference<DynamicArray<Utf8String>>() {};
    private static final TypeReference<DynamicArray<Uint8>> UINT8_ARRAY = new TypeReference<DynamicArray<Uint8>>() {};

    /** ABI 參數解碼成 Java 值；長度不對時丟例外 */
    @SuppressWarnings("rawtypes")
    static List<Object> decodeArgs(String data, TypeReference<?>... types) {
        List<Type> out = FunctionReturnDecoder.decode("0x" + data.substring(10), Utils.convert(List.of(types)));
        if (out.size() != types.length) {
            throw new IllegalArgumentException("unexpected call data");
        }
        List<Object> values = new ArrayList<>();
        for (Type t : out) {
            values.add(t.getValue());
        }
        return values;
    }

    /** 已知的函式翻成人看得懂的字；不認得時回傳 null */
    static String describeCall(String data) {
        if (data == null || data.length() < 10) {
            return null;
        }
        String sel = data.substring(0, 10).toLowerCase();
        try {
            if (sel.equals(selector(GRANT_SIG)) || sel.equals(selector(REVOKE_SIG))) {
                List<Object> a = decodeArgs(data, STR, STR);
                String who = ALL.equals(a.get(0)) ? "all TPM devices" : "initiator " + a.get(0);
                return (sel.equals(selector(GRANT_SIG)) ? "grant " : "revoke ") + who + " service " + a.get(1);
            }
            if (sel.equals(selector(SUSPEND_SIG))) {
                return "suspend Validator " + decodeArgs(data, STR).get(0);
            }
            if (sel.equals(selector(RESUME_SIG))) {
                return "resume Validator " + decodeArgs(data, STR).get(0);
            }
            if (sel.equals(selector(SET_DOMAIN_SIG))) {
                List<Object> a = decodeArgs(data, STR, STR);
                return "move Validator " + a.get(0) + " to domain " + a.get(1);
            }
            if (sel.equals(selector(DEFAULT_DOMAIN_SIG))) {
                return "set default domain " + decodeArgs(data, STR).get(0);
            }
            if (sel.equals(selector(SET_REP_SIG))) {
                List<Object> a = decodeArgs(data, STR, BOOL);
                return (Boolean.TRUE.equals(a.get(1)) ? "mark" : "unmark") + " Validator " + a.get(0) + " as representative";
            }
            if (sel.equals(selector(REP_ABOVE_SIG))) {
                return "use representatives when a domain has more than " + decodeArgs(data, UINT256).get(0) + " Validators";
            }
            if (sel.equals(selector(REBIND_SIG))) {
                List<Object> a = decodeArgs(data, STR, ADDRESS);
                return "rebind voting wallet of " + a.get(0) + " to " + a.get(1);
            }
            if (sel.equals(selector(UNBIND_SIG))) {
                return "unbind voting wallet of " + decodeArgs(data, STR).get(0);
            }
            if (sel.equals(selector(SET_GOVERNANCE_SIG))) {
                return "hand over to governance contract " + decodeArgs(data, ADDRESS).get(0);
            }
            if (sel.equals(selector(SET_SERVICES_SIG))) {
                List<Object> a = decodeArgs(data, STR_ARRAY, UINT8_ARRAY);
                List<?> names = (List<?>) a.get(0);
                List<?> levels = (List<?>) a.get(1);
                if (names.size() != levels.size()) {
                    return null;
                }
                List<String> parts = new ArrayList<>();
                for (int i = 0; i < names.size(); i++) {
                    parts.add(((Utf8String) names.get(i)).getValue() + " → L" + ((Uint8) levels.get(i)).getValue());
                }
                return "set service level " + String.join(", ", parts);
            }
            if (sel.equals(selector(REMOVE_SERVICE_SIG))) {
                return "unlist service " + decodeArgs(data, STR).get(0) + " (treated as L3)";
            }
            if (sel.equals(selector(SET_RULE_SIG))) {
                List<Object> a = decodeArgs(data, UINT8, UINT8, UINT8, UINT8);
                return ruleSummary(((BigInteger) a.get(0)).intValue(), ((BigInteger) a.get(1)).intValue(),
                        ((BigInteger) a.get(2)).intValue(), ((BigInteger) a.get(3)).intValue());
            }
            if (sel.equals(selector(REVIEW_TIMEOUT_SIG))) {
                return "set operator review timeout to " + decodeArgs(data, UINT256).get(0) + " s";
            }
        } catch (Exception e) {
            return null;
        }
        return null;
    }

    static String ruleSummary(int level, int num, int den, int reviewers) {
        return "set L" + level + " rule: floor(n×" + num + "/" + den + ")+1 signatures (" + Math.min(5, 5 * num / Math.max(1, den) + 1)
                + "/5)" + (reviewers > 0 ? " + " + reviewers + " operator approval(s)" : ", no operator approval");
    }

    /** eth_call 失敗時的原因（合約的 require 訊息）；成功時為 null */
    static String revertReason(EthCall resp) {
        if (resp.hasError()) {
            String decoded = decodeRevert(String.valueOf(resp.getError().getData()));
            return decoded != null ? decoded : resp.getError().getMessage();
        }
        if (resp.isReverted()) {
            String r = resp.getRevertReason();
            return r == null || r.isBlank() ? "execution reverted" : r;
        }
        return null;
    }

    /** Error(string) 的 ABI 編碼 → 字串 */
    static String decodeRevert(String hex) {
        if (hex == null) {
            return null;
        }
        String h = hex.replace("\"", "").trim();
        if (!h.toLowerCase().startsWith("0x08c379a0") || h.length() < 10) {
            return null;
        }
        try {
            List<Type> out = FunctionReturnDecoder.decode(
                    "0x" + h.substring(10), Utils.convert(List.of(new TypeReference<Utf8String>() {})));
            return out.isEmpty() ? null : (String) out.get(0).getValue();
        } catch (Exception e) {
            return null;
        }
    }

    // =====================================================================
    // HTTP API（NodeStatusHttp 轉進來；會連鏈，呼叫端不要在 event loop 上執行）
    // =====================================================================

    /**
     * <ul>
     * <li>GET /api/gov：這台的投票身分、參數、最近的提案、目前的發起者角色</li>
     * <li>GET /api/gov/&lt;id&gt;</li>
     * <li>POST /api/gov/propose：{"action":…, 參數…, "description"} 或 {"target","data","description"}。action：
     *     grantInitiator／revokeInitiator {ek, service}、suspendValidator／resumeValidator {ek}、
     *     setValidatorDomain {ek, domain}、setDefaultDomain {domain}、setRepresentative {ek, representative}、
     *     setRepresentativeAbove {n}、rebindWallet {ek, wallet}、unbindWallet {ek}</li>
     * <li>POST /api/gov/&lt;id&gt;/approve|reject|execute</li>
     * </ul>
     * POST 只接受本機（和送任務、取消任務一樣）：投票是這台設備的決定，不能由別台替它投。
     */
    public Reply api(String method, String path, String body, boolean localCaller) {
        if (!config.governanceEnabled()) {
            return Reply.error(404, "Governance contract not configured on this node");
        }
        String rest = path.equals("/api/gov") ? "" : path.substring("/api/gov/".length());
        try {
            if ("GET".equals(method)) {
                if (rest.isEmpty()) {
                    // local：網頁用來決定要不要顯示提案、投票按鈕
                    return Reply.ok(status(20).put("local", localCaller));
                }
                if (rest.matches("\\d{1,9}")) {
                    long id = Long.parseLong(rest);
                    JSONObject p = proposal(id, myEk());
                    return p == null ? Reply.error(404, "No proposal " + id) : Reply.ok(p);
                }
                return Reply.error(404, "Unknown path");
            }
            if (!"POST".equals(method)) {
                return Reply.error(405, "GET or POST only");
            }
            if (!localCaller) {
                return Reply.error(403, "Proposals and votes are only accepted from this machine (localhost)");
            }
            if (rest.equals("propose")) {
                return Reply.ok(propose(new JSONObject(body == null || body.isBlank() ? "{}" : body)));
            }
            String[] parts = rest.split("/");
            if (parts.length == 2 && parts[0].matches("\\d{1,9}")
                    && List.of("approve", "reject", "execute").contains(parts[1])) {
                return Reply.ok(act(Long.parseLong(parts[0]), parts[1]));
            }
            return Reply.error(404, "Unknown path");
        } catch (GovException e) {
            return Reply.error(409, e.getMessage());
        } catch (Exception e) {
            log.warn("[Gov] {} {} failed: {}", method, path, e.toString());
            return Reply.error(500, e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    // =====================================================================
    // 讀
    // =====================================================================

    JSONObject status(int limit) throws GovException {
        Credentials w = wallet();
        String ek = myEk();
        JSONObject out = new JSONObject()
                .put("governance", config.getGovernance())
                .put("initiatorRegistry", config.getInitiatorRegistry())
                .put("servicePolicy", config.getServicePolicy())
                .put("wallet", w.getAddress())
                .put("voterEk", ek == null ? "" : ek)
                .put("canVote", ek != null)
                .put("proposalLifetimeSec", uint(view(config.getGovernance(), "proposalLifetime", List.of(), UINT)))
                .put("recoveryDelaySec", uint(view(config.getGovernance(), "recoveryDelay", List.of(), UINT)))
                .put("recoveryKey", address(view(config.getGovernance(), "recoveryKey", List.of(), ADDR)))
                .put("validatorRegistry", Optional.ofNullable(validatorRegistryOrNull()).orElse(""))
                .put("deviceWallets", Optional.ofNullable(deviceWalletsOrNull()).orElse(""));
        long count = uint(view(config.getGovernance(), "proposalCount", List.of(), UINT));
        out.put("proposalCount", count);
        JSONArray list = new JSONArray();
        for (long id = count - 1; id >= 0 && list.length() < limit; id--) {
            JSONObject p = proposal(id, ek);
            if (p != null) {
                list.put(p);
            }
        }
        out.put("proposals", list);
        if (config.rolesEnabled()) {
            out.put("initiators", grants());
        }
        if (config.policyEnabled() && chain != null) {
            org.gslab.authorization.ServicePolicy.fetch(chain, config.getServicePolicy())
                    .ifPresent(p -> out.put("policy", p.toJson()));
        }
        return out;
    }

    @SuppressWarnings("rawtypes")
    JSONObject proposal(long id, String myEk) throws GovException {
        String gov = config.getGovernance();
        List<Type> info = callOrNull(gov, "getProposalInfo", List.of(new Uint256(id)), List.of(
                new TypeReference<Address>() {},
                new TypeReference<DynamicBytes>() {},
                new TypeReference<Utf8String>() {},
                new TypeReference<Utf8String>() {},
                new TypeReference<Bool>() {}));
        if (info == null) {
            return null;
        }
        List<Type> st = view(gov, "getProposalState", List.of(new Uint256(id)), List.of(
                new TypeReference<Uint8>() {},
                new TypeReference<Uint256>() {},
                new TypeReference<Uint256>() {},
                new TypeReference<Uint256>() {},
                new TypeReference<Uint256>() {},
                new TypeReference<Uint256>() {},
                new TypeReference<Uint256>() {},
                new TypeReference<Uint256>() {}));
        String target = (String) info.get(0).getValue();
        String data = Numeric.toHexString((byte[]) info.get(1).getValue());
        boolean recovery = (Boolean) info.get(4).getValue();
        int status = ((BigInteger) st.get(0).getValue()).intValue();
        long required = uint(st.get(2));
        long approvals = uint(st.get(3));
        long rejections = uint(st.get(4));
        long executableAt = uint(st.get(7));
        long nowSec = System.currentTimeMillis() / 1000;
        boolean canExecute = status == 0
                && (recovery ? nowSec >= executableAt && rejections < required : approvals >= required);
        JSONObject p = new JSONObject()
                .put("id", id)
                .put("status", status < STATUS_NAMES.length ? STATUS_NAMES[status] : String.valueOf(status))
                .put("recovery", recovery)
                .put("target", target)
                .put("targetName", targetName(target))
                .put("action", Optional.ofNullable(describeCall(data)).orElse(data.length() > 10 ? data.substring(0, 10) + "…" : data))
                .put("description", info.get(2).getValue())
                .put("proposerEk", info.get(3).getValue())
                .put("voters", uint(st.get(1)))
                .put("required", required)
                .put("approvals", approvals)
                .put("rejections", rejections)
                .put("createdAt", uint(st.get(5)) * 1000)
                .put("expiresAt", uint(st.get(6)) * 1000)
                .put("canExecute", canExecute)
                .put("data", data);
        if (recovery) {
            p.put("executableAt", executableAt * 1000);
        }
        if (myEk != null) {
            List<Type> v = callOrNull(gov, "voteOf", List.of(new Uint256(id), new Utf8String(myEk)),
                    List.of(new TypeReference<Int8>() {}));
            if (v != null) {
                int vote = ((BigInteger) v.get(0).getValue()).intValue();
                p.put("myVote", vote > 0 ? "approve" : vote < 0 ? "reject" : "none");
            }
        }
        return p;
    }

    @SuppressWarnings("rawtypes")
    JSONArray grants() throws GovException {
        String reg = config.getInitiatorRegistry();
        long n = uint(view(reg, "grantCount", List.of(), UINT));
        JSONArray out = new JSONArray();
        for (long i = 0; i < n; i++) {
            List<Type> g = view(reg, "grantAt", List.of(new Uint256(i)), List.of(
                    new TypeReference<Utf8String>() {},
                    new TypeReference<Utf8String>() {},
                    new TypeReference<Bool>() {}));
            if ((Boolean) g.get(2).getValue()) {
                out.put(new JSONObject().put("ek", g.get(0).getValue()).put("service", g.get(1).getValue()));
            }
        }
        return out;
    }

    /** 這台現在能投票時回傳它的 EK，否則 null */
    @SuppressWarnings("rawtypes")
    String myEk() throws GovException {
        List<Type> r = view(config.getGovernance(), "voterEkOf",
                List.of(new Address(wallet().getAddress())), List.of(new TypeReference<Utf8String>() {}));
        String ek = (String) r.get(0).getValue();
        return ek == null || ek.isEmpty() ? null : ek;
    }

    private String targetName(String target) {
        if (target.equalsIgnoreCase(config.getInitiatorRegistry())) {
            return "InitiatorRegistry";
        }
        if (target.equalsIgnoreCase(config.getGovernance())) {
            return "HiBAGovernance";
        }
        if (target.equalsIgnoreCase(validatorRegistryOrNull())) {
            return "ValidatorRegistry";
        }
        if (target.equalsIgnoreCase(deviceWalletsOrNull())) {
            return "DeviceWallets";
        }
        if (target.equalsIgnoreCase(config.getServicePolicy())) {
            return "ServicePolicy";
        }
        return target;
    }

    /** 治理合約讀 Validator 名單的 ValidatorRegistry；查不到時為 null */
    @SuppressWarnings("rawtypes")
    String validatorRegistryOrNull() {
        String v = validatorRegistry;
        if (v == null) {
            List<Type> r = callOrNull(config.getGovernance(), "validators", List.of(), ADDR);
            v = r == null ? null : address(r);
            validatorRegistry = v;
        }
        return v;
    }

    /** 治理合約認投票錢包的合約（DeviceWallets；第一版是 FileMetadata）；查不到時為 null */
    @SuppressWarnings("rawtypes")
    String deviceWalletsOrNull() {
        String v = deviceWallets;
        if (v == null) {
            List<Type> r = callOrNull(config.getGovernance(), "wallets", List.of(), ADDR);
            v = r == null ? null : address(r);
            deviceWallets = v;
        }
        return v;
    }

    private String required(String address, String what) throws GovException {
        if (address == null) {
            throw new GovException("cannot read the " + what + " address from the governance contract (chain unreachable?)");
        }
        return address;
    }

    // =====================================================================
    // 寫（用這台的設備錢包）
    // =====================================================================

    JSONObject propose(JSONObject req) throws Exception {
        String action = req.optString("action", "");
        String description = req.optString("description", "").trim();
        Call c;
        if (action.isEmpty() && req.has("target") && req.has("data")) {
            String target = req.getString("target").trim();
            String data = req.getString("data").trim();
            if (!target.matches("0x[0-9a-fA-F]{40}") || !data.matches("0x([0-9a-fA-F]{2})+")) {
                throw new GovException("target must be an address and data a hex string");
            }
            c = new Call(target, data, Optional.ofNullable(describeCall(data)).orElse("call " + target));
        } else {
            c = namedCall(action, req);
            // 執行時會失敗的提案（例如已經暫停、已經授權、ValidatorRegistry 還沒交給治理合約）先擋下
            String reason = simulateExecution(c);
            if (reason != null) {
                throw new GovException("this change would fail when executed: " + reason);
            }
        }
        if (description.isEmpty()) {
            description = c.summary();
        }
        String call = FunctionEncoder.encode(new Function("propose", List.of(
                new Address(c.target()), new DynamicBytes(Numeric.hexStringToByteArray(c.data())), new Utf8String(description)),
                List.of()));
        TransactionReceipt r = transact(call);
        long id = proposedId(r);
        log.info("[Gov] Proposed #{} from this node: {} (tx {})", id, description, r.getTransactionHash());
        JSONObject out = new JSONObject().put("tx", r.getTransactionHash()).put("proposalId", id);
        JSONObject p = id >= 0 ? proposal(id, myEk()) : null;
        return p == null ? out : out.put("proposal", p);
    }

    /** 具名的提案：檢查參數（不連鏈）後組出呼叫 */
    Call namedCall(String action, JSONObject req) throws GovException {
        switch (action) {
            case "grantInitiator", "revokeInitiator" -> {
                if (!config.rolesEnabled()) {
                    throw new GovException("InitiatorRegistry not configured on this node");
                }
                String ek = req.optString("ek", "").trim().toUpperCase();
                if (ek.equals("ALL")) {
                    ek = ALL;
                }
                String service = req.optString("service", "").trim();
                if (!(ek.equals(ALL) || ek.matches("[0-9A-F]{16,128}")) || service.isEmpty()) {
                    throw new GovException("ek (hex EK fingerprint, or \"*\" for all TPM devices) and service are required");
                }
                boolean grant = action.equals("grantInitiator");
                if (grant && !ek.equals(ALL) && !chain.isDeviceActive(ek)) {
                    // 只有 TPM 設備（鏈上登記、未撤銷）可以發起任務
                    throw new GovException("EK " + ek.substring(0, 8) + "… is not an active registered TPM device");
                }
                String who = ek.equals(ALL) ? "all TPM devices" : "initiator " + shortEk(ek);
                return new Call(config.getInitiatorRegistry(), grant ? grantData(ek, service) : revokeData(ek, service),
                        (grant ? "grant " : "revoke ") + who + " service " + service);
            }
            case "suspendValidator", "resumeValidator" -> {
                String ek = ekParam(req);
                boolean suspend = action.equals("suspendValidator");
                return new Call(required(validatorRegistryOrNull(), "ValidatorRegistry"),
                        encode(action, new Utf8String(ek)), (suspend ? "suspend" : "resume") + " Validator " + shortEk(ek));
            }
            case "setValidatorDomain" -> {
                String ek = ekParam(req);
                String domain = domainParam(req);
                return new Call(required(validatorRegistryOrNull(), "ValidatorRegistry"),
                        encode("setDomain", new Utf8String(ek), new Utf8String(domain)),
                        "move Validator " + shortEk(ek) + " to domain " + domain);
            }
            case "setDefaultDomain" -> {
                String domain = domainParam(req);
                return new Call(required(validatorRegistryOrNull(), "ValidatorRegistry"),
                        encode("setDefaultDomain", new Utf8String(domain)), "set default domain " + domain);
            }
            case "setRepresentative" -> {
                String ek = ekParam(req);
                if (!(req.opt("representative") instanceof Boolean)) {
                    throw new GovException("representative (true or false) is required");
                }
                boolean on = req.getBoolean("representative");
                return new Call(required(validatorRegistryOrNull(), "ValidatorRegistry"),
                        encode("setRepresentative", new Utf8String(ek), new Bool(on)),
                        (on ? "mark" : "unmark") + " Validator " + shortEk(ek) + " as representative");
            }
            case "setRepresentativeAbove" -> {
                long n = req.optLong("n", -1);
                if (n < 0) {
                    throw new GovException("n (0 = always every Validator votes) is required");
                }
                return new Call(required(validatorRegistryOrNull(), "ValidatorRegistry"),
                        encode("setRepresentativeAbove", new Uint256(n)),
                        "use representatives when a domain has more than " + n + " Validators");
            }
            case "rebindWallet" -> {
                String ek = ekParam(req);
                String w = req.optString("wallet", "").trim();
                if (!w.matches("0x[0-9a-fA-F]{40}")) {
                    throw new GovException("wallet (0x address) is required");
                }
                return new Call(required(deviceWalletsOrNull(), "DeviceWallets"),
                        encode("rebind", new Utf8String(ek), new Address(w)),
                        "rebind voting wallet of " + shortEk(ek) + " to " + w);
            }
            case "unbindWallet" -> {
                String ek = ekParam(req);
                return new Call(required(deviceWalletsOrNull(), "DeviceWallets"),
                        encode("unbind", new Utf8String(ek)), "unbind voting wallet of " + shortEk(ek));
            }
            case "setServiceLevel" -> {
                // {service, level} 或一次多個 {services: {"getFile": 1, …}}
                List<String> names = new ArrayList<>();
                List<Integer> levels = new ArrayList<>();
                JSONObject many = req.optJSONObject("services");
                if (many != null) {
                    for (String k : many.keySet().stream().sorted().toList()) {
                        names.add(serviceName(k));
                        levels.add(levelValue(many.opt(k)));
                    }
                } else {
                    names.add(serviceName(req.optString("service", "")));
                    levels.add(levelValue(req.opt("level")));
                }
                if (names.isEmpty()) {
                    throw new GovException("service and level (0-3), or services {name: level}, are required");
                }
                List<Utf8String> n = names.stream().map(Utf8String::new).toList();
                List<Uint8> l = levels.stream().map(i -> new Uint8(i.longValue())).toList();
                List<String> parts = new ArrayList<>();
                for (int i = 0; i < names.size(); i++) {
                    parts.add(names.get(i) + " → L" + levels.get(i));
                }
                return new Call(policyAddress(),
                        encode("setServices", new DynamicArray<>(Utf8String.class, n), new DynamicArray<>(Uint8.class, l)),
                        "set service level " + String.join(", ", parts));
            }
            case "removeService" -> {
                String name = serviceName(req.optString("service", ""));
                return new Call(policyAddress(), encode("removeService", new Utf8String(name)),
                        "unlist service " + name + " (treated as L3)");
            }
            case "setLevelRule" -> {
                int level = levelValue(req.opt("level"));
                int num = smallInt(req, "num");
                int den = smallInt(req, "den");
                int reviewers = smallInt(req, "reviewers");
                if (den == 0 || num >= den) {
                    throw new GovException("need 0 <= num < den (1/2 = majority, 2/3 = BFT)");
                }
                return new Call(policyAddress(),
                        encode("setRule", new Uint8(level), new Uint8(num), new Uint8(den), new Uint8(reviewers)),
                        ruleSummary(level, num, den, reviewers));
            }
            case "setReviewTimeout" -> {
                long sec = req.optLong("seconds", -1);
                if (sec < 60 || sec > 7 * 86400) {
                    throw new GovException("seconds (60 to 604800) is required");
                }
                return new Call(policyAddress(), encode("setReviewTimeout", new Uint256(sec)),
                        "set operator review timeout to " + sec + " s");
            }
            default -> throw new GovException("unknown action \"" + action + "\"; use " + ACTIONS + " (or give target and data)");
        }
    }

    private String policyAddress() throws GovException {
        if (!config.policyEnabled()) {
            throw new GovException("ServicePolicy not configured on this node");
        }
        return config.getServicePolicy();
    }

    private static String serviceName(String s) throws GovException {
        String n = s == null ? "" : s.trim();
        if (!n.matches("[A-Za-z0-9._-]{1,64}")) {
            throw new GovException("service (letters, digits, . _ -, up to 64) is required");
        }
        return n;
    }

    private static int levelValue(Object v) throws GovException {
        int lv = v instanceof Number num ? num.intValue() : v instanceof String str && str.matches("[0-3]") ? Integer.parseInt(str) : -1;
        if (lv < 0 || lv > 3 || (v instanceof Number num && num.doubleValue() != lv)) {
            throw new GovException("level must be 0, 1, 2 or 3");
        }
        return lv;
    }

    private static int smallInt(JSONObject req, String key) throws GovException {
        Object v = req.opt(key);
        if (!(v instanceof Number num) || num.doubleValue() != num.intValue() || num.intValue() < 0 || num.intValue() > 255) {
            throw new GovException(key + " (0-255) is required");
        }
        return num.intValue();
    }

    private static String ekParam(JSONObject req) throws GovException {
        String ek = req.optString("ek", "").trim().toUpperCase();
        if (!ek.matches("[0-9A-F]{16,128}")) {
            throw new GovException("ek (hex EK fingerprint) is required");
        }
        return ek;
    }

    private static String domainParam(JSONObject req) throws GovException {
        String d = req.optString("domain", "").trim();
        if (!d.matches("[A-Za-z0-9._-]{1,64}")) {
            throw new GovException("domain (letters, digits, . _ -, up to 64) is required");
        }
        return d;
    }

    static String shortEk(String ek) {
        return ek.length() > 8 ? ek.substring(0, 8) + "…" : ek;
    }

    /** 以治理合約的身分模擬這個呼叫；會成功時回傳 null，否則回傳原因 */
    private String simulateExecution(Call c) throws Exception {
        EthCall r = chain.web3j().ethCall(
                        Transaction.createEthCallTransaction(config.getGovernance(), c.target(), c.data()),
                        DefaultBlockParameterName.LATEST)
                .send();
        return revertReason(r);
    }

    JSONObject act(long id, String verb) throws Exception {
        String call = FunctionEncoder.encode(new Function(verb, List.of(new Uint256(id)), List.of()));
        TransactionReceipt r = transact(call);
        log.info("[Gov] {} proposal #{} from this node (tx {})", verb, id, r.getTransactionHash());
        JSONObject out = new JSONObject().put("tx", r.getTransactionHash()).put("proposalId", id).put("action", verb);
        JSONObject p = proposal(id, myEk());
        return p == null ? out : out.put("proposal", p);
    }

    private TransactionReceipt transact(String data) throws Exception {
        Credentials w = wallet();
        Web3j web3j = chain.web3j();
        String gov = config.getGovernance();
        // 先模擬：合約會拒絕時直接回傳原因，不送出注定失敗的交易
        EthCall sim = web3j.ethCall(
                        Transaction.createEthCallTransaction(w.getAddress(), gov, data),
                        DefaultBlockParameterName.LATEST)
                .send();
        String reason = revertReason(sim);
        if (reason != null) {
            throw new GovException(reason);
        }
        long chainId = web3j.ethChainId().send().getChainId().longValue();
        PollingTransactionReceiptProcessor receipts = new PollingTransactionReceiptProcessor(web3j, 1000, 60);
        FastRawTransactionManager tm = DeviceWallet.txManager(web3j, w, chainId, receipts);
        EthSendTransaction sent = tm.sendTransaction(BigInteger.ZERO, GAS_LIMIT, gov, data, BigInteger.ZERO);
        if (sent.hasError()) {
            tm.resetNonce();
            throw new GovException("transaction rejected by the node: " + sent.getError().getMessage());
        }
        TransactionReceipt r = receipts.waitForTransactionReceipt(sent.getTransactionHash());
        if (!r.isStatusOK()) {
            throw new GovException("transaction " + r.getTransactionHash() + " reverted");
        }
        return r;
    }

    private long proposedId(TransactionReceipt r) {
        String topic = EventEncoder.buildEventSignature(PROPOSED_EVENT);
        for (Log l : r.getLogs()) {
            List<String> t = l.getTopics();
            if (t.size() >= 2 && topic.equalsIgnoreCase(t.get(0))) {
                return Numeric.toBigInt(t.get(1)).longValue();
            }
        }
        return -1;
    }

    private Credentials wallet() throws GovException {
        Credentials w = wallet;
        if (w == null) {
            try {
                w = DeviceWallet.loadOrCreate(Path.of("."));
            } catch (Exception e) {
                throw new GovException("Cannot load device wallet: " + e.getMessage());
            }
            wallet = w;
        }
        return w;
    }

    // =====================================================================
    // 查詢小工具
    // =====================================================================

    private static final List<TypeReference<?>> UINT = List.of(new TypeReference<Uint256>() {});
    private static final List<TypeReference<?>> ADDR = List.of(new TypeReference<Address>() {});

    @SuppressWarnings("rawtypes")
    private List<Type> view(String contract, String name, List<Type> in, List<TypeReference<?>> out)
            throws GovException {
        List<Type> r = callOrNull(contract, name, in, out);
        if (r == null) {
            throw new GovException(name + "() on " + contract + " failed (chain unreachable?)");
        }
        return r;
    }

    /** 查詢失敗（含 require 失敗，例如提案編號不存在）時為 null */
    @SuppressWarnings("rawtypes")
    private List<Type> callOrNull(String contract, String name, List<Type> in, List<TypeReference<?>> out) {
        Optional<List<Type>> r = chain.callView(contract, new Function(name, new ArrayList<>(in), out));
        return r.filter(x -> x.size() == out.size()).orElse(null);
    }

    @SuppressWarnings("rawtypes")
    private static long uint(List<Type> r) {
        return uint(r.get(0));
    }

    @SuppressWarnings("rawtypes")
    private static long uint(Type t) {
        return ((BigInteger) t.getValue()).longValue();
    }

    @SuppressWarnings("rawtypes")
    private static String address(List<Type> r) {
        return (String) r.get(0).getValue();
    }
}
