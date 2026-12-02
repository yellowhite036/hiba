package org.gslab.security;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import lombok.extern.slf4j.Slf4j;
import org.gslab.sdns.CrossSite;

/**
 * 連出去時，對方必須是哪個 EK（C2b）。
 *
 * <p>C1 只確認對方是「某台已登記的設備」。知道要連的是哪一台時，這裡再確認是不是「那一台」：
 * <ul>
 * <li>反向通道：上層連 {@code localhost:<port>} 會經 SSH 到某台下層 broker。port 分給哪個 EK，就只接受那個 EK，
 *     舊通道沒關乾淨或別台搶到同一個 port 時，檔案不會送到錯的設備。</li>
 * <li>{@code CrossSite.upperBrokerEks}：寫死上層 broker 的 EK（公網位址被別台已登記設備接走時不會連上它）。</li>
 * </ul>
 * 由 {@link TlsIdentityHandler} 在用戶端確認對方聲明後比對；不符時與其他身分確認失敗相同
 * （enforce 斷線，其他模式只寫 log）。明文連線（channelTls=off／accept 的用戶端）不檢查。
 */
@Slf4j
public final class PeerPins {

    /** 設定檔裡寫的 EK 至少要這麼長（可只寫前段） */
    public static final int MIN_PIN_LENGTH = 16;

    private static final Map<Integer, String> ekByReversePort = new ConcurrentHashMap<>();

    private PeerPins() {}

    /** 反向通道 port 分給了這個 EK */
    public static void pinReversePort(int port, String ek) {
        if (ek == null || ek.isBlank()) {
            return;
        }
        String old = ekByReversePort.put(port, ek);
        if (old == null || !old.equalsIgnoreCase(ek)) {
            log.info("[Identity] Reverse channel port {} belongs to EK {}", port, FileTransferAuth.shortId(ek));
        }
    }

    /** 連到 remote 時預期的 EK（沒有指定時為 null） */
    public static String expectedEk(SocketAddress remote) {
        if (!(remote instanceof InetSocketAddress a)) {
            return null;
        }
        InetAddress ip = a.getAddress();
        if (ip != null && ip.isLoopbackAddress()) {
            return ekByReversePort.get(a.getPort());
        }
        CrossSite cs = CrossSite.get();
        String ek = cs.pinnedEk(a.getHostString());
        if (ek == null && ip != null) {
            ek = cs.pinnedEk(ip.getHostAddress());
        }
        return ek;
    }

    /** @return null 表示符合（或沒有指定），否則為原因 */
    static String check(SocketAddress remote, String peerEk) {
        String expected = expectedEk(remote);
        if (expected == null || matches(expected, peerEk)) {
            return null;
        }
        return "expected EK " + FileTransferAuth.shortId(expected) + " at " + remote + ", but the peer is EK "
                + FileTransferAuth.shortId(peerEk);
    }

    /** 完全相同，或 expected 是 peerEk 的前段（至少 {@link #MIN_PIN_LENGTH} 字）；不分大小寫 */
    public static boolean matches(String expected, String peerEk) {
        if (expected == null || peerEk == null) {
            return false;
        }
        String e = expected.trim().toUpperCase();
        String p = peerEk.trim().toUpperCase();
        return e.equals(p) || (e.length() >= MIN_PIN_LENGTH && p.startsWith(e));
    }

    /** 測試用 */
    static void reset() {
        ekByReversePort.clear();
    }
}
