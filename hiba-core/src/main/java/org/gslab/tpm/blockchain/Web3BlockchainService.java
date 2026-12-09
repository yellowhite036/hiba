package org.gslab.tpm.blockchain;

import io.reactivex.disposables.Disposable;
import java.math.BigInteger;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import lombok.extern.slf4j.Slf4j;
import org.gslab.tpm.PublicKeyCacheService;
import org.gslab.tpm.blockchain.contract.TPMDeviceRegistry;
import org.web3j.crypto.Credentials;
import org.web3j.protocol.Web3j;
import org.web3j.protocol.core.DefaultBlockParameterName;
import org.web3j.protocol.core.methods.response.TransactionReceipt;
import org.web3j.abi.FunctionEncoder;
import org.web3j.abi.FunctionReturnDecoder;
import org.web3j.abi.TypeReference;
import org.web3j.abi.datatypes.Address;
import org.web3j.abi.datatypes.Bool;
import org.web3j.abi.datatypes.Function;
import org.web3j.abi.datatypes.Type;
import org.web3j.protocol.core.methods.request.Transaction;
import org.web3j.protocol.core.methods.response.EthCall;
import org.web3j.tx.RawTransactionManager;
import org.web3j.tx.ReadonlyTransactionManager;
import org.web3j.tx.TransactionManager;
import org.web3j.tx.gas.ContractGasProvider;
import org.web3j.tx.gas.StaticGasProvider;

/**
 * 區塊鏈服務 - 與 TPMDeviceRegistry 智慧合約互動
 * <p>
 * 提供與以太坊區塊鏈上的 TPMDeviceRegistry 智慧合約互動的功能，
 * 包括設備註冊、查詢、撤銷以及事件監聽等。
 * </p>
 *
 * <h2>使用範例</h2>
 *
 * <pre>{@code
 * // 建立服務實例
 * Web3BlockchainService service = new Web3BlockchainService.Builder()
 *         .rpcUrl("http://localhost:8545")
 *         .contractAddress("0x...")
 *         .privateKey("0x...")
 *         .build();
 *
 * // 註冊設備
 * service.registerDevice(ekFingerprint, publicKeyBase64);
 *
 * // 查詢公鑰
 * Optional<PublicKey> publicKey = service.getPublicKey(ekFingerprint);
 *
 * // 啟動事件監聽
 * service.startEventListeners();
 *
 * // 關閉服務
 * service.close();
 * }</pre>
 *
 * @author TPM Test Project
 */
@Slf4j
public class Web3BlockchainService implements AutoCloseable {

    private static final String KEY_ALGORITHM = "RSA";

    // 預設 Gas 設定
    private static final BigInteger DEFAULT_GAS_PRICE = BigInteger.valueOf(20_000_000_000L); // 20 Gwei
    private static final BigInteger DEFAULT_GAS_LIMIT = BigInteger.valueOf(500_000L);

    private final Web3j web3j;
    private final TPMDeviceRegistry contract;
    private final PublicKeyCacheService cacheService;
    /** 送交易用的帳號位址；唯讀模式（沒有設定私鑰）為 null */
    private final String senderAddress;

    private static final String ZERO_ADDRESS = "0x0000000000000000000000000000000000000000";
    /** RPC 連不上時暫停查詢，避免每次查詢都卡在連線逾時（見 {@link ChainCircuitBreaker}） */
    private final ChainCircuitBreaker breaker = new ChainCircuitBreaker();
    /** 這次鏈離線期間已經記錄過「改用最後已知公鑰」的設備（避免每則訊息都寫 log） */
    private final Set<String> lastKnownNotified = ConcurrentHashMap.newKeySet();

    // 事件訂閱
    private Disposable deviceRegisteredSubscription;
    private Disposable deviceRevokedSubscription;
    private Disposable deviceReactivatedSubscription;

    private volatile boolean isListening = false;

    // ============ 建構函數 ============

    private Web3BlockchainService(
            Web3j web3j, TPMDeviceRegistry contract, PublicKeyCacheService cacheService, String senderAddress) {
        this.web3j = web3j;
        this.contract = contract;
        this.cacheService = cacheService;
        this.senderAddress = senderAddress;
        // 鏈恢復：一般快取全部重新查詢一次（離線期間可能有設備被撤銷），最後已知公鑰保留
        breaker.onRecovered(() -> {
            lastKnownNotified.clear();
            if (cacheService != null) {
                // PublicKeyCacheService 的 log 受 TPM_LOG_LEVEL 限制（預設不顯示），在這裡記錄
                log.info("[Blockchain] Re-verifying all cached public keys against the blockchain");
                cacheService.expireAllFresh();
            }
        });
        log.debug("Web3 blockchain service initialized");
        log.debug("   Contract address: {}", contract.getContractAddress());

        // TODO 加入區塊鏈智慧合約事件監聽機制
        // startEventListeners();
    }

    // ============ Builder 模式 ============

    /**
     * Builder 用於建立 Web3BlockchainService 實例
     */
    public static class Builder {
        private String rpcUrl = "http://localhost:8545";
        private String networkId = "1";
        private String contractAddress;
        private String privateKey;
        private BigInteger gasPrice = DEFAULT_GAS_PRICE;
        private BigInteger gasLimit = DEFAULT_GAS_LIMIT;
        private int pollingInterval = 1500;
        private int pollingAttempts = 40;
        private PublicKeyCacheService cacheService;

        public Builder rpcUrl(String rpcUrl) {
            this.rpcUrl = rpcUrl;
            return this;
        }

        public Builder networkId(String networkId) {
            this.networkId = networkId;
            return this;
        }

        public Builder contractAddress(String contractAddress) {
            this.contractAddress = contractAddress;
            return this;
        }

        public Builder privateKey(String privateKey) {
            this.privateKey = privateKey;
            return this;
        }

        public Builder gasPrice(BigInteger gasPrice) {
            this.gasPrice = gasPrice;
            return this;
        }

        public Builder gasLimit(BigInteger gasLimit) {
            this.gasLimit = gasLimit;
            return this;
        }

        public Builder pollingInterval(int pollingInterval) {
            this.pollingInterval = pollingInterval;
            return this;
        }

        public Builder pollingAttempts(int pollingAttempts) {
            this.pollingAttempts = pollingAttempts;
            return this;
        }

        public Builder cacheService(PublicKeyCacheService cacheService) {
            // 可選：設定自訂的快取服務
            this.cacheService = cacheService;
            return this;
        }

        public Web3BlockchainService build() {
            if (contractAddress == null || contractAddress.isEmpty()) {
                throw new IllegalArgumentException("Contract address is required");
            }
            Web3j web3j = Web3j.build(RpcHttp.service(rpcUrl));
            ContractGasProvider gasProvider = new StaticGasProvider(gasPrice, gasLimit);
            TransactionManager txManager;
            String sender;
            if (privateKey == null || privateKey.isBlank()) {
                // 沒有私鑰：唯讀模式。HiBA 執行時只需要查公鑰／狀態，登記、撤銷由管理者另外用 admin key 執行
                txManager = new ReadonlyTransactionManager(web3j, ZERO_ADDRESS);
                sender = null;
                log.info("[Blockchain] TPM device registry in read-only mode (no privateKey configured)");
            } else {
                Credentials credentials = Credentials.create(privateKey.trim());
                txManager = new RawTransactionManager(
                        web3j, credentials, Long.parseLong(networkId), pollingAttempts, pollingInterval);
                sender = credentials.getAddress();
            }

            TPMDeviceRegistry contract = TPMDeviceRegistry.load(contractAddress, web3j, txManager, gasProvider);

            return new Web3BlockchainService(web3j, contract, cacheService, sender);
        }
    }

    // ============ 設備註冊功能 ============

    /**
     * 註冊設備到區塊鏈
     *
     * @param ekFingerprint TPM EK 指紋
     * @param publicKey     設備公鑰
     * @return 交易回執
     */
    public TransactionReceipt registerDevice(String ekFingerprint, PublicKey publicKey) throws Exception {
        String publicKeyBase64 = Base64.getEncoder().encodeToString(publicKey.getEncoded());
        return registerDevice(ekFingerprint, publicKeyBase64);
    }

    /**
     * 註冊設備到區塊鏈
     *
     * @param ekFingerprint   TPM EK 指紋
     * @param publicKeyBase64 設備公鑰（Base64 編碼）
     * @return 交易回執
     */
    public TransactionReceipt registerDevice(String ekFingerprint, String publicKeyBase64) throws Exception {
        log.debug("[Blockchain] Registering device...");
        log.debug("   EK Fingerprint: {}...", truncate(ekFingerprint, 16));

        TransactionReceipt receipt =
                contract.registerDevice(ekFingerprint, publicKeyBase64).send();

        if (receipt.isStatusOK()) {
            log.debug("[Blockchain] Device registered successfully");
            log.debug("   Transaction hash: {}", receipt.getTransactionHash());
            log.debug("   Block number: {}", receipt.getBlockNumber());
            log.debug("   Gas used: {}", receipt.getGasUsed());

            // 更新快取
            if (cacheService != null) {
                PublicKey publicKey = decodePublicKey(publicKeyBase64);
                cacheService.put(ekFingerprint, publicKey);
            }
        } else {
            log.error("[Blockchain] Device registration failed");
            log.error("   Transaction hash: {}", receipt.getTransactionHash());
        }

        return receipt;
    }

    /**
     * 註冊設備到區塊鏈（如果尚未註冊）
     * <p>
     * 此方法會先檢查設備是否已註冊，避免重複註冊導致的交易失敗。
     * 適合用於伺服器啟動時的設備註冊。
     * </p>
     *
     * @param ekFingerprint   TPM EK 指紋
     * @param publicKeyBase64 設備公鑰（Base64 編碼）
     * @return 交易回執（若設備已存在則返回 null）
     */
    public TransactionReceipt registerDeviceIfNotExists(String ekFingerprint, String publicKeyBase64) throws Exception {
        log.debug("[Blockchain] Checking and registering device...");
        log.debug("   EK Fingerprint: {}...", truncate(ekFingerprint, 16));

        // 先檢查設備是否已註冊
        if (isDeviceRegistered(ekFingerprint)) {
            log.debug("[Blockchain] Device already registered, skipping registration");

            // 檢查設備是否為啟用狀態
            if (!isDeviceActive(ekFingerprint)) {
                log.debug("[Blockchain] Device was revoked, reactivating...");
                return reactivateDevice(ekFingerprint);
            }

            // 更新快取（確保快取是最新的）
            if (cacheService != null) {
                try {
                    PublicKey publicKey = decodePublicKey(publicKeyBase64);
                    cacheService.put(ekFingerprint, publicKey);
                } catch (Exception e) {
                    log.warn("Failed to update cache: {}", e.getMessage());
                }
            }

            return null; // 設備已存在，無需註冊
        }

        // 設備未註冊，執行註冊
        return registerDevice(ekFingerprint, publicKeyBase64);
    }

    /**
     * 註冊設備到區塊鏈（如果尚未註冊）
     *
     * @param ekFingerprint TPM EK 指紋
     * @param publicKey     設備公鑰
     * @return 交易回執（若設備已存在則返回 null）
     */
    public TransactionReceipt registerDeviceIfNotExists(String ekFingerprint, PublicKey publicKey) throws Exception {
        String publicKeyBase64 = Base64.getEncoder().encodeToString(publicKey.getEncoded());
        return registerDeviceIfNotExists(ekFingerprint, publicKeyBase64);
    }

    /**
     * 非同步註冊設備
     */
    public CompletableFuture<TransactionReceipt> registerDeviceAsync(String ekFingerprint, String publicKeyBase64) {
        return contract.registerDevice(ekFingerprint, publicKeyBase64)
                .sendAsync()
                .whenComplete((receipt, error) -> {
                    if (error != null) {
                        log.error("[Blockchain] Async registration failed: {}", error.getMessage());
                    } else if (receipt.isStatusOK()) {
                        log.debug("[Blockchain] Async registration successful: {}", receipt.getTransactionHash());
                    }
                });
    }

    /**
     * 註冊設備（含元資料）
     */
    public TransactionReceipt registerDeviceWithMetadata(String ekFingerprint, String publicKeyBase64, String metadata)
            throws Exception {
        log.debug("[Blockchain] Registering device (with metadata)...");

        TransactionReceipt receipt = contract.registerDeviceWithMetadata(ekFingerprint, publicKeyBase64, metadata)
                .send();

        if (receipt.isStatusOK()) {
            log.debug("[Blockchain] Device registered successfully (with metadata)");
            log.debug("   Transaction hash: {}", receipt.getTransactionHash());
        }

        return receipt;
    }

    // ============ 設備查詢功能 ============

    /**
     * 從快取或區塊鏈查詢設備公鑰（優先使用快取）
     * <p>
     * 這是推薦的查詢方法，會先從快取查詢，快取未命中時才查詢區塊鏈。
     * </p>
     *
     * @param ekFingerprint TPM EK 指紋
     * @return 設備公鑰
     */
    public Optional<PublicKey> getPublicKeyWithCache(String ekFingerprint) {
        // 若快取服務可用，先嘗試從快取取得
        if (cacheService != null) {
            Optional<PublicKey> cachedKey = cacheService.get(ekFingerprint);
            if (cachedKey.isPresent()) {
                return cachedKey;
            }
        }

        // 快取未命中，從區塊鏈查詢並更新快取
        Optional<PublicKey> publicKey = getPublicKey(ekFingerprint);
        if (cacheService == null) {
            return publicKey;
        }
        if (publicKey.isPresent()) {
            cacheService.put(ekFingerprint, publicKey.get());
            return publicKey;
        }
        if (isChainAvailable()) {
            // 鏈是通的、但查不到：設備沒註冊或已撤銷，最後已知公鑰也不能再用
            cacheService.invalidate(ekFingerprint);
            return publicKey;
        }
        // 鏈連不上：沿用最後一次從鏈上驗證過的公鑰（最多 24 小時）
        Optional<PublicKey> lastKnown = cacheService.getLastKnown(ekFingerprint);
        if (lastKnown.isPresent() && lastKnownNotified.add(ekFingerprint)) {
            log.info(
                    "[Blockchain] RPC unreachable, using last verified public key for {}...",
                    truncate(ekFingerprint, 16));
        }
        return lastKnown;
    }

    /**
     * 從區塊鏈查詢設備公鑰（不使用快取）
     *
     * @param ekFingerprint TPM EK 指紋
     * @return 設備公鑰
     */
    public Optional<PublicKey> getPublicKey(String ekFingerprint) {
        if (!breaker.allowRequest()) {
            log.debug("[Blockchain] RPC unreachable, skipping public key query");
            return Optional.empty();
        }
        log.debug("[Blockchain] Querying device public key...");
        log.debug("   EK Fingerprint: {}...", truncate(ekFingerprint, 16));

        try {
            String publicKeyBase64 = contract.getPublicKey(ekFingerprint).send();
            breaker.recordSuccess();

            if (publicKeyBase64 == null || publicKeyBase64.isEmpty()) {
                log.warn("[Blockchain] Device not registered or revoked: {}...", truncate(ekFingerprint, 16));
                return Optional.empty();
            }

            PublicKey publicKey = decodePublicKey(publicKeyBase64);
            log.debug("[Blockchain] Query successful");

            return Optional.of(publicKey);

        } catch (Exception e) {
            if (!breaker.recordFailure(e)) {
                log.error("[Blockchain] Query failed: {}", e.getMessage());
            }
            return Optional.empty();
        }
    }

    /**
     * 檢查設備是否已註冊
     */
    public boolean isDeviceRegistered(String ekFingerprint) {
        if (!breaker.allowRequest()) {
            return false;
        }
        try {
            boolean result = contract.isDeviceRegistered(ekFingerprint).send();
            breaker.recordSuccess();
            return result;
        } catch (Exception e) {
            if (!breaker.recordFailure(e)) {
                log.error("[Blockchain] Failed to check device registration status: {}", e.getMessage());
            }
            return false;
        }
    }

    /**
     * 檢查設備是否啟用中
     */
    public boolean isDeviceActive(String ekFingerprint) {
        if (!breaker.allowRequest()) {
            return false;
        }
        try {
            boolean result = contract.isDeviceActive(ekFingerprint).send();
            breaker.recordSuccess();
            return result;
        } catch (Exception e) {
            if (!breaker.recordFailure(e)) {
                log.error("[Blockchain] Failed to check device active status: {}", e.getMessage());
            }
            return false;
        }
    }

    /**
     * 取得已註冊設備總數
     */
    public long getDeviceCount() {
        if (!breaker.allowRequest()) {
            return 0;
        }
        try {
            long result = contract.getDeviceCount().send().longValue();
            breaker.recordSuccess();
            return result;
        } catch (Exception e) {
            if (!breaker.recordFailure(e)) {
                log.error("[Blockchain] Failed to get total device count: {}", e.getMessage());
            }
            return 0;
        }
    }

    /**
     * 取得啟用中設備數量
     */
    public long getActiveDeviceCount() {
        if (!breaker.allowRequest()) {
            return 0;
        }
        try {
            long result = contract.getActiveDeviceCount().send().longValue();
            breaker.recordSuccess();
            return result;
        } catch (Exception e) {
            if (!breaker.recordFailure(e)) {
                log.error("[Blockchain] Failed to get active device count: {}", e.getMessage());
            }
            return 0;
        }
    }

    /**
     * 列出所有已註冊設備的 EK 指紋與註冊資訊（節點狀態頁用）。
     * 查詢失敗時直接丟出例外，讓呼叫端知道鏈上資料不可用，而不是當成「沒有設備」。
     *
     * @return EK 指紋 → 註冊資訊（依註冊順序）
     */
    public Map<String, TPMDeviceRegistry.DeviceInfo> listRegisteredDevices() throws Exception {
        // 背景執行（節點狀態頁），不受斷路器限制；但結果會告訴斷路器鏈是否恢復
        final int pageSize = 100;
        Map<String, TPMDeviceRegistry.DeviceInfo> devices = new LinkedHashMap<>();
        try {
            long total = contract.getDeviceCount().send().longValue();
            for (long offset = 0; offset < total; offset += pageSize) {
                List<String> page = contract.getRegisteredDevices(
                                BigInteger.valueOf(offset), BigInteger.valueOf(pageSize))
                        .send();
                for (String ek : page) {
                    devices.put(ek, contract.getDeviceInfo(ek).send());
                }
            }
        } catch (Exception e) {
            breaker.recordFailure(e);
            throw e;
        }
        breaker.recordSuccess();
        return devices;
    }

    // ============ 設備管理功能 ============

    /**
     * 撤銷設備
     */
    public TransactionReceipt revokeDevice(String ekFingerprint) throws Exception {
        log.debug("[Blockchain] Revoking device...");
        log.debug("   EK Fingerprint: {}...", truncate(ekFingerprint, 16));

        TransactionReceipt receipt = contract.revokeDevice(ekFingerprint).send();

        if (receipt.isStatusOK()) {
            log.debug("[Blockchain] Device revoked successfully");
            log.debug("   Transaction hash: {}", receipt.getTransactionHash());

            // 從快取中移除
            if (cacheService != null) {
                cacheService.invalidate(ekFingerprint);
            }
        } else {
            log.error("[Blockchain] Revocation failed");
        }

        return receipt;
    }

    /**
     * 重新啟用設備
     */
    public TransactionReceipt reactivateDevice(String ekFingerprint) throws Exception {
        log.debug("[Blockchain] Reactivating device...");
        log.debug("   EK Fingerprint: {}...", truncate(ekFingerprint, 16));

        TransactionReceipt receipt = contract.reactivateDevice(ekFingerprint).send();

        if (receipt.isStatusOK()) {
            log.debug("[Blockchain] Device reactivated successfully");
            log.debug("   Transaction hash: {}", receipt.getTransactionHash());
        }

        return receipt;
    }

    /**
     * 更新設備公鑰
     */
    public TransactionReceipt updatePublicKey(String ekFingerprint, String newPublicKeyBase64) throws Exception {
        log.debug("[Blockchain] Updating device public key...");

        TransactionReceipt receipt =
                contract.updatePublicKey(ekFingerprint, newPublicKeyBase64).send();

        if (receipt.isStatusOK()) {
            log.debug("[Blockchain] Public key updated successfully");

            // 更新快取
            if (cacheService != null) {
                PublicKey publicKey = decodePublicKey(newPublicKeyBase64);
                cacheService.put(ekFingerprint, publicKey);
            }
        }

        return receipt;
    }

    // ============ 批次操作 ============

    /**
     * 批次註冊設備
     */
    public TransactionReceipt batchRegisterDevices(List<String> ekFingerprints, List<String> publicKeys)
            throws Exception {
        log.debug("[Blockchain] Batch registering devices: {} devices", ekFingerprints.size());

        TransactionReceipt receipt =
                contract.batchRegisterDevices(ekFingerprints, publicKeys).send();

        if (receipt.isStatusOK()) {
            log.debug("[Blockchain] Batch registration completed");
            log.debug("   Transaction hash: {}", receipt.getTransactionHash());
            log.debug("   Gas used: {}", receipt.getGasUsed());
        }

        return receipt;
    }

    /**
     * 批次撤銷設備
     */
    public TransactionReceipt batchRevokeDevices(List<String> ekFingerprints) throws Exception {
        log.debug("[Blockchain] Batch revoking devices: {} devices", ekFingerprints.size());

        TransactionReceipt receipt = contract.batchRevokeDevices(ekFingerprints).send();

        if (receipt.isStatusOK()) {
            log.debug("[Blockchain] Batch revocation completed");

            // 從快取中移除
            if (cacheService != null) {
                ekFingerprints.forEach(cacheService::invalidate);
            }
        }

        return receipt;
    }

    // ============ 事件監聽 ============

    /**
     * 啟動事件監聽器
     */
    public void startEventListeners() {
        if (isListening) {
            log.warn("Event listeners are already running");
            return;
        }

        log.debug("Starting blockchain event listeners...");
        isListening = true;

        // 監聽設備註冊事件
        deviceRegisteredSubscription = contract.deviceRegisteredEventFlowable(
                        DefaultBlockParameterName.LATEST, DefaultBlockParameterName.LATEST)
                .subscribe(
                        event -> {
                            log.debug("[Event] New device registered");
                            log.debug("   EK Fingerprint: {}...", truncate(event.ekFingerprint, 16));
                            log.debug("   Timestamp: {}", event.timestamp);
                            onDeviceRegistered(event.ekFingerprint);
                        },
                        error -> log.error("Failed to listen for device registration events: {}", error.getMessage()));

        // 監聽設備撤銷事件
        deviceRevokedSubscription = contract.deviceRevokedEventFlowable(
                        DefaultBlockParameterName.LATEST, DefaultBlockParameterName.LATEST)
                .subscribe(
                        event -> {
                            log.debug("[Event] Device revoked");
                            log.debug("   EK Fingerprint: {}...", truncate(event.ekFingerprint, 16));
                            log.debug("   Timestamp: {}", event.timestamp);
                            onDeviceRevoked(event.ekFingerprint);
                        },
                        error -> log.error("Failed to listen for device revocation events: {}", error.getMessage()));

        // 監聽設備重新啟用事件
        deviceReactivatedSubscription = contract.deviceReactivatedEventFlowable(
                        DefaultBlockParameterName.LATEST, DefaultBlockParameterName.LATEST)
                .subscribe(
                        event -> {
                            log.debug("[Event] Device reactivated");
                            log.debug("   EK Fingerprint: {}...", truncate(event.ekFingerprint, 16));
                            log.debug("   Timestamp: {}", event.timestamp);
                            onDeviceReactivated(event.ekFingerprint);
                        },
                        error -> log.error("Failed to listen for device reactivation events: {}", error.getMessage()));

        log.debug("Event listeners started");
    }

    /**
     * 停止事件監聽器
     */
    public void stopEventListeners() {
        log.debug("Stopping blockchain event listeners...");
        isListening = false;

        if (deviceRegisteredSubscription != null && !deviceRegisteredSubscription.isDisposed()) {
            deviceRegisteredSubscription.dispose();
        }
        if (deviceRevokedSubscription != null && !deviceRevokedSubscription.isDisposed()) {
            deviceRevokedSubscription.dispose();
        }
        if (deviceReactivatedSubscription != null && !deviceReactivatedSubscription.isDisposed()) {
            deviceReactivatedSubscription.dispose();
        }

        log.debug("Event listeners stopped");
    }

    // ============ 事件處理回調 ============

    /**
     * 設備註冊事件處理
     */
    protected void onDeviceRegistered(String ekFingerprint) {
        // 可以在這裡預載入公鑰到快取
        if (cacheService != null) {
            getPublicKey(ekFingerprint).ifPresent(publicKey -> cacheService.put(ekFingerprint, publicKey));
        }
    }

    /**
     * 設備撤銷事件處理
     */
    protected void onDeviceRevoked(String ekFingerprint) {
        // 從快取中移除已撤銷的設備
        if (cacheService != null) {
            cacheService.invalidate(ekFingerprint);
        }
    }

    /**
     * 設備重新啟用事件處理
     */
    protected void onDeviceReactivated(String ekFingerprint) {
        // 重新載入公鑰到快取
        if (cacheService != null) {
            getPublicKey(ekFingerprint).ifPresent(publicKey -> cacheService.put(ekFingerprint, publicKey));
        }
    }

    // ============ 工具方法 ============

    /**
     * 解碼 Base64 公鑰
     * <p>
     * 使用 MIME decoder 來處理可能包含換行符的 Base64 字串
     * （例如從區塊鏈讀取的 PEM 格式公鑰）
     * </p>
     */
    private PublicKey decodePublicKey(String publicKeyBase64) throws Exception {
        // 使用 MIME decoder，可以處理包含換行符和空白的 Base64
        byte[] publicKeyBytes = Base64.getMimeDecoder().decode(publicKeyBase64);
        X509EncodedKeySpec keySpec = new X509EncodedKeySpec(publicKeyBytes);
        KeyFactory keyFactory = KeyFactory.getInstance(KEY_ALGORITHM);
        return keyFactory.generatePublic(keySpec);
    }

    /**
     * 截斷字串
     */
    private String truncate(String str, int maxLength) {
        if (str == null) return "null";
        return str.length() > maxLength ? str.substring(0, maxLength) : str;
    }

    /**
     * 區塊鏈目前是否可用（false＝RPC 連不上，查詢暫停中）。
     * 查詢回傳空值時，可用它分辨「設備沒註冊」和「鏈暫時無法使用」。
     */
    public boolean isChainAvailable() {
        return !breaker.isOpen();
    }

    /** 最近一次 RPC 連線失敗的原因；正常時為 null */
    public String chainUnavailableReason() {
        return breaker.lastError();
    }

    /**
     * 取得合約地址
     */
    public String getContractAddress() {
        return contract.getContractAddress();
    }

    /** 送交易用的帳號位址；唯讀模式（沒有設定私鑰）時為 empty */
    public Optional<String> getSenderAddress() {
        return Optional.ofNullable(senderAddress);
    }

    /**
     * 查詢某位址在 TPMDeviceRegistry 是否有管理權（owner 或 admins[address]）。
     *
     * @return true／false；鏈連不上或查詢失敗時為 empty
     */
    public Optional<Boolean> isRegistryAdmin(String address) {
        if (address == null || breaker.isOpen()) {
            return Optional.empty();
        }
        try {
            String owner = contract.owner().send();
            if (owner != null && owner.equalsIgnoreCase(address)) {
                return Optional.of(true);
            }
            Function fn = new Function(
                    "admins", List.<Type>of(new Address(address)), List.<TypeReference<?>>of(new TypeReference<Bool>() {}));
            EthCall resp = web3j.ethCall(
                            Transaction.createEthCallTransaction(ZERO_ADDRESS, getContractAddress(), FunctionEncoder.encode(fn)),
                            DefaultBlockParameterName.LATEST)
                    .send();
            if (resp.hasError()) {
                log.debug("[Blockchain] admins() query failed: {}", resp.getError().getMessage());
                return Optional.empty();
            }
            @SuppressWarnings("rawtypes")
            List<Type> out = FunctionReturnDecoder.decode(resp.getValue(), fn.getOutputParameters());
            return out.isEmpty() ? Optional.empty() : Optional.of((Boolean) out.get(0).getValue());
        } catch (Exception e) {
            log.debug("[Blockchain] admin check failed: {}", e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 對任意合約做唯讀查詢（eth_call），共用這個服務的 RPC 連線與斷路器。
     *
     * @return 解碼後的回傳值；鏈連不上、斷路器開啟或查詢失敗時為 empty
     */
    @SuppressWarnings("rawtypes")
    /** 底層連線（治理合約投票時用設備錢包送交易） */
    public Web3j web3j() {
        return web3j;
    }

    public Optional<List<Type>> callView(String contractAddress, Function fn) {
        if (contractAddress == null || contractAddress.isBlank() || breaker.isOpen()) {
            return Optional.empty();
        }
        try {
            EthCall resp = web3j.ethCall(
                            Transaction.createEthCallTransaction(ZERO_ADDRESS, contractAddress, FunctionEncoder.encode(fn)),
                            DefaultBlockParameterName.LATEST)
                    .send();
            if (resp.hasError()) {
                log.debug("[Blockchain] {}() query failed: {}", fn.getName(), resp.getError().getMessage());
                return Optional.empty();
            }
            List<Type> out = FunctionReturnDecoder.decode(resp.getValue(), fn.getOutputParameters());
            return out.isEmpty() ? Optional.empty() : Optional.of(out);
        } catch (Exception e) {
            log.debug("[Blockchain] {}() query failed: {}", fn.getName(), e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 背景檢查：設定的私鑰若是鏈上管理員就發出警告（HiBA 執行時不需要管理權，放在節點上等於誰拿到這台就能登記／撤銷設備）。
     * 鏈連不上時每 30 秒重試，最多 20 次；不會影響啟動。
     */
    public void warnIfAdminKeyAsync() {
        if (senderAddress == null) {
            return;
        }
        Thread t = new Thread(() -> {
            for (int i = 0; i < 20; i++) {
                Optional<Boolean> admin = isRegistryAdmin(senderAddress);
                if (admin.isPresent()) {
                    if (admin.get()) {
                        log.warn("[Security] BlockchainTPMRegistry.privateKey ({}) is a registry ADMIN. HiBA only needs "
                                + "read access: set it to \"\" in env.json and keep the admin key off this machine "
                                + "(see deploy/hiba_dist/move_admin_key.sh)", senderAddress);
                    } else {
                        log.info("[Blockchain] Registry account {} has no admin rights (OK)", senderAddress);
                    }
                    return;
                }
                try {
                    Thread.sleep(30_000);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }, "registry-admin-check");
        t.setDaemon(true);
        t.start();
    }

    /**
     * 檢查是否正在監聽事件
     */
    public boolean isListening() {
        return isListening;
    }

    // ============ Closeable 實作 ============

    @Override
    public void close() {
        log.debug("Closing blockchain service...");
        stopEventListeners();
        web3j.shutdown();
        log.debug("Blockchain service closed");
    }
}
