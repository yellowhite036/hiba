package org.gslab.message_hiba;

/**
 * TLS 連線建立後雙方送出的第一則訊息：「EK 為 … 的設備，這次啟動用的 TLS 公鑰雜湊是 …」，由 TPM 簽章。
 * 收到的一方確認雜湊等於握手時對方憑證的公鑰、簽章能用鏈上這個 EK 的公鑰驗證（見 {@code ChannelTls}）。
 * 內容可以公開：沒有對應的 TLS 私鑰，拿到聲明也無法冒充。
 */
public class TlsIdentityProof extends Message {

    private static final long serialVersionUID = 1L;

    private final String ek;
    private final String tlsKeySha256;
    private final long issuedAt;
    private final long expiresAt;
    /** Base64；沒有 TPM 時為 null（對方會判定驗證失敗） */
    private final String signature;

    public TlsIdentityProof(String ek, String tlsKeySha256, long issuedAt, long expiresAt, String signature) {
        this.ek = ek;
        this.tlsKeySha256 = tlsKeySha256;
        this.issuedAt = issuedAt;
        this.expiresAt = expiresAt;
        this.signature = signature;
    }

    public String getEk() {
        return ek;
    }

    public String getTlsKeySha256() {
        return tlsKeySha256;
    }

    public long getIssuedAt() {
        return issuedAt;
    }

    public long getExpiresAt() {
        return expiresAt;
    }

    public String getSignature() {
        return signature;
    }
}
