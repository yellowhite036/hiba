package org.gslab.security;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.netty.channel.ChannelPipeline;
import io.netty.handler.ssl.ClientAuth;
import io.netty.handler.ssl.OptionalSslHandler;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.util.InsecureTrustManagerFactory;
import io.netty.util.AttributeKey;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.util.Base64;
import java.util.Date;
import java.util.HexFormat;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.gslab.message_hiba.TlsIdentityProof;
import org.gslab.sdns.HiBAInitial;
import org.gslab.tpm.TPMService;
import org.gslab.tpm.blockchain.Web3BlockchainService;
import org.json.JSONObject;

/**
 * 節點之間連線的 TLS，與 TPM 身分綁定（C1，設計見 docs/TLS_TPM_DESIGN.md）。
 *
 * <ul>
 * <li>每次啟動產生一把 TLS 金鑰（EC P-256，只在記憶體）與自簽憑證；TLS 層不檢查憑證鏈。</li>
 * <li>TPM 簽章金鑰簽一份聲明（{@link TlsIdentityProof}）：EK、TLS 公鑰的 SHA-256、有效期限。</li>
 * <li>握手後雙方先交換聲明（{@link TlsIdentityHandler}）：公鑰雜湊要等於握手時對方憑證的公鑰，
 *     簽章要能用鏈上這個 EK 的公鑰驗證（未登記或已撤銷的設備查不到公鑰）。</li>
 * </ul>
 *
 * env.json {@code TransferSecurity.channelTls}（節點 env.json 不會被自動更新覆蓋，程式內預設 accept）：
 * <pre>
 * off      伺服器只收明文；用戶端明文
 * accept   伺服器明文、TLS 都收；用戶端明文；身分確認失敗只寫 log
 * prefer   伺服器明文、TLS 都收；用戶端 TLS；身分確認失敗只寫 log
 * enforce  伺服器只收 TLS；用戶端 TLS；身分確認失敗就斷線
 * </pre>
 */
@Slf4j
public final class ChannelTls {

    public enum Mode {
        OFF,
        ACCEPT,
        PREFER,
        ENFORCE;

        public static Mode parse(String s, Mode def) {
            if (s == null || s.isBlank()) {
                return def;
            }
            try {
                return Mode.valueOf(s.trim().toUpperCase());
            } catch (IllegalArgumentException e) {
                log.warn("[TLS] Unknown channelTls mode '{}', using {}", s, def);
                return def;
            }
        }

        /** 用戶端是否發起 TLS */
        public boolean clientUsesTls() {
            return this == PREFER || this == ENFORCE;
        }
    }

    public static final String PREFIX = "HIBA-TLS-BINDING-V1";
    public static final Mode DEFAULT_MODE = Mode.ACCEPT;
    /** 聲明有效期限；HiBA 每次啟動（含自動更新）都會重新產生 */
    static final long VALIDITY_MS = 7L * 24 * 3600_000;
    /** 剩下不到這麼久就換新的金鑰與聲明 */
    static final long RENEW_BEFORE_MS = 24L * 3600_000;
    static final long MAX_SKEW_MS = 5 * 60_000L;

    /** 這條連線經 TLS 身分確認的對方 EK（MessageTPMVerifyHandler 用來檢查每則訊息的 deviceId） */
    public static final AttributeKey<String> TLS_PEER_EK = AttributeKey.valueOf("hiba.tlsPeerEk");

    private static volatile Mode mode;
    /** EK → 鏈上公鑰（未登記或已撤銷時為 empty）；測試可替換 */
    static volatile Function<String, Optional<PublicKey>> keyLookup = ek -> Optional.empty();
    /** 本機 TPM；測試可替換 */
    static volatile Supplier<TPMService> tpm = () -> HiBAInitial.tpmService;

    private static volatile Identity identity;
    private static final Set<String> announcedPeers = ConcurrentHashMap.newKeySet();

    /** 本機這次啟動的 TLS 身分 */
    record Identity(
            KeyPair keyPair,
            X509Certificate certificate,
            String tlsKeySha256,
            TlsIdentityProof proof,
            SslContext server,
            SslContext client) {}

    private ChannelTls() {}

    /** HiBANetwork 建好 TPMDeviceRegistry 服務後呼叫 */
    public static void init(Web3BlockchainService chain) {
        if (chain != null) {
            keyLookup = chain::getPublicKeyWithCache;
        }
        Mode m = mode();
        log.info("[TLS] channelTls={}", m.name().toLowerCase());
        if (m != Mode.OFF) {
            current(); // 啟動時就產生金鑰與 TPM 聲明，避免第一條連線等待
        }
    }

    public static Mode mode() {
        Mode m = mode;
        if (m == null) {
            synchronized (ChannelTls.class) {
                if (mode == null) {
                    mode = load("./env.json");
                }
                m = mode;
            }
        }
        return m;
    }

    /** EK 在鏈上登記的公鑰（有快取；未登記或已撤銷時為 empty）。管理服務等其他驗證 TPM 簽章的地方共用 */
    public static Optional<PublicKey> publicKeyOf(String ek) {
        if (ek == null || ek.isBlank()) {
            return Optional.empty();
        }
        Optional<PublicKey> pk = keyLookup.apply(ek);
        return pk == null ? Optional.empty() : pk;
    }

    /** 測試用 */
    static void setMode(Mode m) {
        mode = m;
    }

    /** 測試用 */
    static void reset() {
        identity = null;
        announcedPeers.clear();
    }

    static Mode load(String envJsonPath) {
        try {
            JSONObject block = new JSONObject(Files.readString(Path.of(envJsonPath))).optJSONObject("TransferSecurity");
            return Mode.parse(block == null ? null : block.optString("channelTls", null), DEFAULT_MODE);
        } catch (Exception e) {
            log.warn("[TLS] Cannot read {}: {} — using channelTls={}", envJsonPath, e.getMessage(), DEFAULT_MODE);
            return DEFAULT_MODE;
        }
    }

    /** 目前的 TLS 身分；第一次呼叫或快過期時產生新的。失敗時回傳 null（連線改走明文） */
    static Identity current() {
        Identity id = identity;
        if (id != null && id.proof().getExpiresAt() - System.currentTimeMillis() > RENEW_BEFORE_MS) {
            return id;
        }
        synchronized (ChannelTls.class) {
            id = identity;
            if (id == null || id.proof().getExpiresAt() - System.currentTimeMillis() <= RENEW_BEFORE_MS) {
                try {
                    id = create();
                    identity = id;
                } catch (Exception | LinkageError e) {
                    // 失敗時不讓連線初始化跟著失敗：回傳舊的身分或 null（連線改走明文）
                    log.error("[TLS] Cannot create the TLS identity: {}", e.toString());
                    return identity;
                }
            }
            return id;
        }
    }

    static Identity create() throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
        kpg.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair kp = kpg.generateKeyPair();
        long now = System.currentTimeMillis();
        long expires = now + VALIDITY_MS;
        X509Certificate cert = selfSigned(kp, now, expires);
        String keyHash = sha256Hex(kp.getPublic().getEncoded());

        String ek = null;
        String sig = null;
        TPMService t = tpm.get();
        if (t == null) {
            log.warn("[TLS] No TPM: the identity proof is unsigned, peers will not be able to verify this node");
        } else {
            ek = t.getEKFingerprint();
            sig = Base64.getEncoder().encodeToString(t.sign(payload(ek, keyHash, now, expires)));
        }
        TlsIdentityProof proof = new TlsIdentityProof(ek, keyHash, now, expires, sig);

        SslContext server = SslContextBuilder.forServer(kp.getPrivate(), cert)
                .clientAuth(ClientAuth.REQUIRE)
                .trustManager(InsecureTrustManagerFactory.INSTANCE) // 身分由 TPM 聲明確認，不靠憑證鏈
                .protocols("TLSv1.3")
                .build();
        SslContext client = SslContextBuilder.forClient()
                .keyManager(kp.getPrivate(), cert)
                .trustManager(InsecureTrustManagerFactory.INSTANCE)
                .protocols("TLSv1.3")
                .build();
        log.info(
                "[TLS] New TLS key {} bound to EK {} until {}",
                keyHash.substring(0, 12),
                ek == null ? "(no TPM)" : FileTransferAuth.shortId(ek),
                new Date(expires));
        return new Identity(kp, cert, keyHash, proof, server, client);
    }

    /**
     * 自己組一張最精簡的自簽 X.509（v1，無擴充欄位）：TLS 只需要它來攜帶公鑰，身分由 TPM 聲明確認。
     * 不用 BouncyCastle 的 bcpkix：web3j 帶進舊版 BouncyCastle，混用會在執行時出現 NoSuchFieldError。
     */
    static X509Certificate selfSigned(KeyPair kp, long notBefore, long notAfter) throws Exception {
        byte[] ecdsaSha256 = der(0x30, der(0x06, new byte[] {0x2A, (byte) 0x86, 0x48, (byte) 0xCE, 0x3D, 0x04, 0x03, 0x02}));
        byte[] name = der(
                0x30,
                der(0x31, der(0x30, der(0x06, new byte[] {0x55, 0x04, 0x03}), der(0x0C, "HiBA node".getBytes(UTF_8)))));
        byte[] validity = der(0x30, utcTime(notBefore - MAX_SKEW_MS), utcTime(notAfter));
        byte[] tbs = der(
                0x30,
                der(0x02, new BigInteger(63, new SecureRandom()).add(BigInteger.ONE).toByteArray()),
                ecdsaSha256,
                name,
                validity,
                name,
                kp.getPublic().getEncoded()); // SubjectPublicKeyInfo（DER）
        Signature s = Signature.getInstance("SHA256withECDSA");
        s.initSign(kp.getPrivate());
        s.update(tbs);
        byte[] sig = s.sign();
        byte[] bitString = new byte[sig.length + 1]; // 第一個 byte：未使用位元數 0
        System.arraycopy(sig, 0, bitString, 1, sig.length);
        byte[] cert = der(0x30, tbs, ecdsaSha256, der(0x03, bitString));
        return (X509Certificate) java.security.cert.CertificateFactory.getInstance("X.509")
                .generateCertificate(new java.io.ByteArrayInputStream(cert));
    }

    private static byte[] utcTime(long millis) {
        String t = java.time.format.DateTimeFormatter.ofPattern("yyMMddHHmmss'Z'")
                .withZone(java.time.ZoneOffset.UTC)
                .format(java.time.Instant.ofEpochMilli(millis));
        return der(0x17, t.getBytes(UTF_8));
    }

    /** DER 的 tag-length-value */
    private static byte[] der(int tag, byte[]... parts) {
        int len = 0;
        for (byte[] p : parts) {
            len += p.length;
        }
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(len + 6);
        out.write(tag);
        if (len < 0x80) {
            out.write(len);
        } else if (len < 0x100) {
            out.write(0x81);
            out.write(len);
        } else if (len < 0x10000) {
            out.write(0x82);
            out.write(len >> 8);
            out.write(len);
        } else {
            out.write(0x83);
            out.write(len >> 16);
            out.write(len >> 8);
            out.write(len);
        }
        for (byte[] p : parts) {
            out.writeBytes(p);
        }
        return out.toByteArray();
    }

    static byte[] payload(String ek, String keyHash, long issuedAt, long expiresAt) {
        return String.join("\n", PREFIX, nz(ek), nz(keyHash), Long.toString(issuedAt), Long.toString(expiresAt))
                .getBytes(UTF_8);
    }

    // -------------------------------------------------------------------------
    // pipeline

    /** 伺服器端：加在 pipeline 最前面（8091、8093、8088） */
    public static void installServer(ChannelPipeline p) {
        installServer(p, mode());
    }

    static void installServer(ChannelPipeline p, Mode m) {
        if (m == Mode.OFF) {
            return;
        }
        Identity id = current();
        if (id == null) {
            return;
        }
        if (m == Mode.ENFORCE) {
            p.addFirst("tls", id.server().newHandler(p.channel().alloc()));
        } else {
            p.addFirst("tls", new OptionalSslHandler(id.server())); // 明文與 TLS 都收
        }
    }

    /** 用戶端：加在 pipeline 最前面（prefer、enforce 才使用 TLS） */
    public static void installClient(ChannelPipeline p) {
        installClient(p, mode());
    }

    static void installClient(ChannelPipeline p, Mode m) {
        if (!m.clientUsesTls()) {
            return;
        }
        Identity id = current();
        if (id == null) {
            return;
        }
        p.addFirst("tls", id.client().newHandler(p.channel().alloc()));
    }

    /** 加在解碼器之後、TPM 驗證之前 */
    public static void installIdentityCheck(ChannelPipeline p) {
        installIdentityCheck(p, mode());
    }

    static void installIdentityCheck(ChannelPipeline p, Mode m) {
        if (m != Mode.OFF) {
            p.addLast("tlsIdentity", new TlsIdentityHandler(m));
        }
    }

    // -------------------------------------------------------------------------
    // 驗證

    /** 本機的聲明（沒有身分時為 null） */
    static TlsIdentityProof ownProof() {
        Identity id = current();
        return id == null ? null : id.proof();
    }

    /**
     * 驗證對方的聲明。
     *
     * @param peerCertificate 握手時對方出示的憑證
     * @return null 表示通過，否則是原因
     */
    static String verify(TlsIdentityProof p, Certificate peerCertificate) {
        if (p == null) {
            return "no identity proof";
        }
        if (p.getEk() == null || p.getSignature() == null) {
            return "identity proof is unsigned (peer has no TPM)";
        }
        if (peerCertificate == null) {
            return "peer presented no certificate";
        }
        String presented = sha256Hex(peerCertificate.getPublicKey().getEncoded());
        if (!presented.equalsIgnoreCase(nz(p.getTlsKeySha256()))) {
            return "proof is for TLS key " + shortHash(p.getTlsKeySha256()) + " but the peer presented "
                    + shortHash(presented) + " (relayed proof?)";
        }
        long now = System.currentTimeMillis();
        if (p.getExpiresAt() < now) {
            return "identity proof expired";
        }
        if (p.getIssuedAt() > now + MAX_SKEW_MS) {
            return "identity proof issued in the future (clock skew?)";
        }
        Optional<PublicKey> pk;
        try {
            pk = keyLookup.apply(p.getEk());
        } catch (RuntimeException e) {
            pk = Optional.empty();
        }
        if (pk == null || pk.isEmpty()) {
            return "EK " + FileTransferAuth.shortId(p.getEk()) + " is not registered or is revoked";
        }
        try {
            Signature s = Signature.getInstance(TPMService.SIGNATURE_ALGORITHM);
            s.initVerify(pk.get());
            s.update(payload(p.getEk(), p.getTlsKeySha256(), p.getIssuedAt(), p.getExpiresAt()));
            if (!s.verify(Base64.getDecoder().decode(p.getSignature()))) {
                return "TPM signature on the identity proof is invalid";
            }
        } catch (Exception e) {
            return "TPM signature on the identity proof is invalid: " + e.getMessage();
        }
        return null;
    }

    /** 每個對方 EK 第一次確認時寫 INFO，之後只寫 DEBUG（短連線很多） */
    static boolean firstTime(String ek) {
        return announcedPeers.add(ek);
    }

    static String sha256Hex(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    static String shortHash(String h) {
        return h == null ? "?" : h.substring(0, Math.min(12, h.length()));
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }
}
