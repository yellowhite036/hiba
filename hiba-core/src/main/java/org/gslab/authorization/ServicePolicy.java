package org.gslab.authorization;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.gslab.tpm.blockchain.Web3BlockchainService;
import org.json.JSONArray;
import org.json.JSONObject;
import org.web3j.abi.TypeReference;
import org.web3j.abi.datatypes.DynamicArray;
import org.web3j.abi.datatypes.Function;
import org.web3j.abi.datatypes.Type;
import org.web3j.abi.datatypes.Utf8String;
import org.web3j.abi.datatypes.generated.Uint256;
import org.web3j.abi.datatypes.generated.Uint8;

/**
 * 任務安全閘門的鏈上政策（ServicePolicy 合約，docs/VALIDATOR_DESIGN.md）：服務 → 風險等級，各等級的簽章門檻與人工核准人數。
 * <p>
 * 整份政策一次讀進來（服務表＋規則），快取 {@link #CACHE_MS}；鏈連不上時沿用最後一次的結果（最多 {@link #STALE_LIMIT_MS}）。
 * 沒有登記的服務一律當作 {@link #UNLISTED_LEVEL}（和合約相同）。
 * </p>
 */
@Slf4j
public class ServicePolicy {

    static final long CACHE_MS = 30_000;
    static final long STALE_LIMIT_MS = 24L * 3600 * 1000;
    public static final int LEVELS = 4;
    public static final int UNLISTED_LEVEL = 3;

    /** 一個等級的規則：網域 n 台時需要 floor(n × num / den) + 1 個簽章，以及 reviewers 個人工核准 */
    public record Rule(int num, int den, int reviewers) {
        public int required(int n) {
            return n <= 0 || den <= 0 ? 0 : Math.min(n, n * num / den + 1);
        }

        public String fraction() {
            return num + "/" + den;
        }
    }

    /** 某個服務查到的結果 */
    public record Level(String service, int level, boolean listed, Rule rule, long policyVersion) {
        public String label() {
            return "L" + level + (listed ? "" : " (not listed)");
        }
    }

    /** 整份政策 */
    public record Snapshot(long version, Map<String, Integer> services, List<Rule> rules, long reviewTimeoutSec, long fetchedAt) {

        public Level levelOf(String service) {
            Integer lv = service == null ? null : services.get(service);
            int level = lv == null ? UNLISTED_LEVEL : lv;
            return new Level(service, level, lv != null, rules.get(level), version);
        }

        public JSONObject toJson() {
            JSONObject svc = new JSONObject();
            services.forEach(svc::put);
            JSONArray rs = new JSONArray();
            for (int i = 0; i < rules.size(); i++) {
                Rule r = rules.get(i);
                rs.put(new JSONObject()
                        .put("level", i)
                        .put("signatures", r.fraction())
                        .put("requiredOf5", r.required(5))
                        .put("reviewers", r.reviewers()));
            }
            return new JSONObject()
                    .put("version", version)
                    .put("services", svc)
                    .put("rules", rs)
                    .put("unlistedLevel", UNLISTED_LEVEL)
                    .put("reviewTimeoutSec", reviewTimeoutSec);
        }
    }

    private final Supplier<Optional<Snapshot>> fetcher;
    private final LongSupplier clock;
    private final String source;
    private volatile Snapshot cached;

    ServicePolicy(Supplier<Optional<Snapshot>> fetcher, LongSupplier clock, String source) {
        this.fetcher = fetcher;
        this.clock = clock;
        this.source = source;
    }

    public static ServicePolicy onChain(Web3BlockchainService chain, String address) {
        return new ServicePolicy(() -> fetch(chain, address), System::currentTimeMillis, "ServicePolicy " + address);
    }

    /** 目前的政策；從沒讀到過、或太久沒讀到時為 empty */
    public Optional<Snapshot> current() {
        Snapshot c = cached;
        long now = clock.getAsLong();
        if (c != null && now - c.fetchedAt() < CACHE_MS) {
            return Optional.of(c);
        }
        Optional<Snapshot> fresh;
        try {
            fresh = fetcher.get();
        } catch (RuntimeException e) {
            log.debug("[Policy] Read failed: {}", e.getMessage());
            fresh = Optional.empty();
        }
        if (fresh.isPresent()) {
            Snapshot f = fresh.get();
            Snapshot stamped = new Snapshot(f.version(), f.services(), f.rules(), f.reviewTimeoutSec(), now);
            if (c == null || c.version() != f.version()) {
                log.info("[Policy] Service policy version {} loaded from {}: {} services listed", f.version(), source,
                        f.services().size());
            }
            cached = stamped;
            return Optional.of(stamped);
        }
        if (c != null && now - c.fetchedAt() < STALE_LIMIT_MS) {
            return Optional.of(c);
        }
        return Optional.empty();
    }

    public String source() {
        return source;
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    public static Optional<Snapshot> fetch(Web3BlockchainService chain, String address) {
        Function services = new Function(
                "getServices",
                List.of(),
                List.<TypeReference<?>>of(
                        new TypeReference<Uint256>() {},
                        new TypeReference<DynamicArray<Utf8String>>() {},
                        new TypeReference<DynamicArray<Uint8>>() {}));
        Function rules = new Function(
                "getRules",
                List.of(),
                List.<TypeReference<?>>of(
                        new TypeReference<Uint256>() {},
                        new TypeReference<DynamicArray<Uint8>>() {},
                        new TypeReference<DynamicArray<Uint8>>() {},
                        new TypeReference<DynamicArray<Uint8>>() {},
                        new TypeReference<Uint256>() {}));
        Optional<List<Type>> s = chain.callView(address, services);
        Optional<List<Type>> r = chain.callView(address, rules);
        if (s.isEmpty() || r.isEmpty() || s.get().size() < 3 || r.get().size() < 5) {
            return Optional.empty();
        }
        try {
            long v1 = ((BigInteger) s.get().get(0).getValue()).longValue();
            long v2 = ((BigInteger) r.get().get(0).getValue()).longValue();
            if (v1 != v2) {
                return Optional.empty(); // 兩次查詢之間政策剛好被改：下次再讀
            }
            List<String> names = new ArrayList<>();
            for (Utf8String n : (List<Utf8String>) s.get().get(1).getValue()) {
                names.add(n.getValue());
            }
            List<Integer> levels = ints((List<Uint8>) s.get().get(2).getValue());
            List<Integer> num = ints((List<Uint8>) r.get().get(1).getValue());
            List<Integer> den = ints((List<Uint8>) r.get().get(2).getValue());
            List<Integer> rev = ints((List<Uint8>) r.get().get(3).getValue());
            long timeout = ((BigInteger) r.get().get(4).getValue()).longValue();
            return Optional.of(build(v1, names, levels, num, den, rev, timeout));
        } catch (RuntimeException e) {
            log.warn("[Policy] Cannot decode ServicePolicy at {}: {}", address, e.getMessage());
            return Optional.empty();
        }
    }

    /** 檢查並組成 Snapshot（格式不對時丟 IllegalArgumentException） */
    static Snapshot build(long version, List<String> names, List<Integer> levels, List<Integer> num, List<Integer> den,
            List<Integer> reviewers, long reviewTimeoutSec) {
        if (names.size() != levels.size() || num.size() != LEVELS || den.size() != LEVELS || reviewers.size() != LEVELS) {
            throw new IllegalArgumentException("unexpected policy shape");
        }
        Map<String, Integer> svc = new LinkedHashMap<>();
        for (int i = 0; i < names.size(); i++) {
            int lv = levels.get(i);
            if (lv < 0 || lv >= LEVELS) {
                throw new IllegalArgumentException("level out of range for " + names.get(i));
            }
            svc.put(names.get(i), lv);
        }
        List<Rule> rs = new ArrayList<>();
        for (int i = 0; i < LEVELS; i++) {
            if (den.get(i) <= 0 || num.get(i) >= den.get(i)) {
                throw new IllegalArgumentException("bad rule for level " + i);
            }
            rs.add(new Rule(num.get(i), den.get(i), reviewers.get(i)));
        }
        return new Snapshot(version, Collections.unmodifiableMap(svc), List.copyOf(rs), reviewTimeoutSec, 0);
    }

    private static List<Integer> ints(List<Uint8> in) {
        List<Integer> out = new ArrayList<>();
        for (Uint8 u : in) {
            out.add(u.getValue().intValue());
        }
        return out;
    }
}
