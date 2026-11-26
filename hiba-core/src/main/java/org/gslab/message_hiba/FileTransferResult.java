package org.gslab.message_hiba;

import java.io.Serializable;

/**
 * 檔案傳輸的最終結果，由接收端在傳輸結束（收完宣告的大小）或拒絕時回給傳送端。
 * <p>
 * {@code accepted}：檔案是否留在接收端。log 模式下不合規則仍會寫入，這時 accepted=true、{@code reason} 為警告內容。
 * 舊版接收端不會送這個物件，傳送端只能以「已收到的位元組數」判斷（見 FileTransferClientHandler）。
 * </p>
 */
public record FileTransferResult(String transferId, boolean accepted, String reason) implements Serializable {

    private static final long serialVersionUID = 1L;

    public static FileTransferResult ok(String transferId) {
        return new FileTransferResult(transferId, true, null);
    }

    public static FileTransferResult warning(String transferId, String reason) {
        return new FileTransferResult(transferId, true, reason);
    }

    public static FileTransferResult rejected(String transferId, String reason) {
        return new FileTransferResult(transferId, false, reason);
    }

    /** 傳送端本地產生的失敗（連不上、中途斷線等） */
    public static FileTransferResult failed(String reason) {
        return new FileTransferResult(null, false, reason);
    }

    @Override
    public String toString() {
        return (accepted ? "accepted" : "rejected") + (reason != null ? " (" + reason + ")" : "");
    }
}
