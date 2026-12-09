package org.gslab.authorization;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.function.LongSupplier;
import lombok.extern.slf4j.Slf4j;
import org.gslab.tpm.blockchain.Web3BlockchainService;
import org.web3j.abi.TypeReference;
import org.web3j.abi.datatypes.Bool;
import org.web3j.abi.datatypes.Function;
import org.web3j.abi.datatypes.Type;
import org.web3j.abi.datatypes.Utf8String;

/**
 * 發起者角色：鏈上 InitiatorRegistry（只有治理合約能改）記錄哪台設備可以發起哪些服務。
 * <p>
 * 查詢結果快取 {@link #CACHE_MS}；鏈連不上時沿用最後一次的結果（最多 {@link #STALE_LIMIT_MS}），
 * 從沒查到過就回傳 empty（呼叫端視為「無法確認」）。
 * </p>
 */
@Slf4j
public class InitiatorRoles {

    static final long CACHE_MS = 30_000;
    static final long STALE_LIMIT_MS = 24L * 3600 * 1000;

    private record Cached(boolean allowed, long at) {}

    /** (ek, service) → 有沒有角色；查不到為 empty */
    private final BiFunction<String, String, Optional<Boolean>> lookup;
    private final LongSupplier clock;
    private final String source;
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();

    InitiatorRoles(BiFunction<String, String, Optional<Boolean>> lookup, LongSupplier clock, String source) {
        this.lookup = lookup;
        this.clock = clock;
        this.source = source;
    }

    /** 登記在名單上的 EK 為 "*"：所有鏈上登記、未撤銷的 TPM 設備（發起憑據的簽章檢查已確認是這種設備） */
    public static final String ALL_DEVICES = "*";

    /** 讀鏈上的 InitiatorRegistry：這台設備自己的角色，或「所有 TPM 設備」的角色 */
    public static InitiatorRoles onChain(Web3BlockchainService chain, String registryAddress) {
        return new InitiatorRoles(
                (ek, service) -> either(
                        () -> isAllowed(chain, registryAddress, ek, service),
                        () -> isAllowed(chain, registryAddress, ALL_DEVICES, service)),
                System::currentTimeMillis,
                "InitiatorRegistry " + registryAddress);
    }

    /** 自己的角色或所有設備的角色，有一個是 true 就是 true；都查不到才是 empty */
    static Optional<Boolean> either(
            java.util.function.Supplier<Optional<Boolean>> own, java.util.function.Supplier<Optional<Boolean>> all) {
        Optional<Boolean> a = own.get();
        if (a.orElse(false)) {
            return a;
        }
        Optional<Boolean> b = all.get();
        if (b.orElse(false)) {
            return b;
        }
        return a.isPresent() && b.isPresent() ? Optional.of(false) : Optional.empty();
    }

    @SuppressWarnings("rawtypes")
    private static Optional<Boolean> isAllowed(
            Web3BlockchainService chain, String registryAddress, String ek, String service) {
        Function fn = new Function(
                "isAllowed",
                List.of(new Utf8String(ek), new Utf8String(service)),
                List.<TypeReference<?>>of(new TypeReference<Bool>() {}));
        Optional<List<Type>> out = chain.callView(registryAddress, fn);
        return out.map(r -> (Boolean) r.get(0).getValue());
    }

    /** 這台設備能不能發起這個服務；無法確認（鏈連不上又沒有快取）時為 empty */
    public Optional<Boolean> allowed(String ek, String service) {
        String key = ek + "\n" + service;
        long now = clock.getAsLong();
        Cached c = cache.get(key);
        if (c != null && now - c.at() < CACHE_MS) {
            return Optional.of(c.allowed());
        }
        Optional<Boolean> fresh;
        try {
            fresh = lookup.apply(ek, service);
        } catch (RuntimeException e) {
            log.debug("[Auth] Initiator role lookup failed: {}", e.getMessage());
            fresh = Optional.empty();
        }
        if (fresh.isPresent()) {
            cache.put(key, new Cached(fresh.get(), now));
            return fresh;
        }
        if (c != null && now - c.at() < STALE_LIMIT_MS) {
            return Optional.of(c.allowed());
        }
        return Optional.empty();
    }

    public String source() {
        return source;
    }
}
