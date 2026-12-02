package org.gslab.security;

import java.net.SocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONObject;

/**
 * 節點名稱與 EK 的綁定（C2a，C2b 起存檔）。
 *
 * <p>broker 用節點自己報的名稱登記下層節點（{@code clients}、{@code reverseChannelList}），名稱本身沒有任何保證。
 * 這裡把名稱綁到「第一次用這個名稱登入、且訊息簽章已驗證」的 EK：之後同一個名稱只接受同一個 EK，
 * 別台已登記的設備不能冒用名稱接走反向通道、任務與檔案。
 *
 * <ul>
 * <li>綁定寫在 {@link #DEFAULT_FILE}（{@link #useFile} 之後），broker 重啟後沿用，不會變成先到先得。
 *     設備換了 TPM 但沿用名稱時：停 HiBA、從檔案刪掉那個名稱、再啟動。</li>
 * <li>同一個 EK 改名可以（舊名稱仍綁在這個 EK）。</li>
 * <li>{@code channelTls=enforce} 時拒絕；其他模式只寫 log（與 {@link ChannelTls} 相同的分階段方式）。</li>
 * </ul>
 */
@Slf4j
public final class NodeIdentityBinding {

    /** 相對於 HiBA 的工作目錄（~/HiBA） */
    public static final String DEFAULT_FILE = "./identity_bindings.json";

    private static final NodeIdentityBinding INSTANCE = new NodeIdentityBinding();

    private final Map<String, String> ekByName = new ConcurrentHashMap<>();
    /** null：只在記憶體（單元測試、尚未呼叫 useFile） */
    private Path file;

    public static NodeIdentityBinding get() {
        return INSTANCE;
    }

    /** 讀入已存的綁定，之後新的綁定都寫回這個檔案（啟動時呼叫一次） */
    public synchronized void useFile(Path f) {
        this.file = f;
        if (!Files.exists(f)) {
            return;
        }
        try {
            JSONObject o = new JSONObject(Files.readString(f));
            int n = 0;
            for (String name : o.keySet()) {
                String ek = o.optString(name, "").trim();
                if (!name.isBlank() && !ek.isEmpty()) {
                    ekByName.putIfAbsent(name, ek);
                    n++;
                }
            }
            log.info("[Identity] Loaded {} name binding(s) from {}", n, f);
        } catch (Exception e) {
            log.warn("[Identity] Cannot read {} ({}), starting with no saved bindings", f, e.getMessage());
        }
    }

    /**
     * @param name 對方報的節點名稱
     * @param ek   這則訊息簽章驗證過的 EK（{@code MessageTPMVerifyHandler.PEER_EK_FINGERPRINT}），沒有時為 null
     * @return null 表示通過，否則為原因
     */
    public synchronized String check(String name, String ek) {
        if (name == null || name.isBlank()) {
            return "no node name";
        }
        if (ek == null || ek.isBlank()) {
            return "no verified identity for " + name + " (unsigned message)";
        }
        String bound = ekByName.get(name);
        if (bound == null) {
            ekByName.put(name, ek);
            log.info("[Identity] {} bound to EK {}", name, FileTransferAuth.shortId(ek));
            save();
            return null;
        }
        if (bound.equalsIgnoreCase(ek)) {
            return null;
        }
        return "name " + name + " is bound to EK " + FileTransferAuth.shortId(bound) + ", but the sender is EK "
                + FileTransferAuth.shortId(ek);
    }

    /**
     * 檢查並依 {@code channelTls} 模式決定是否接受。
     *
     * @param what 被檢查的動作（寫進 log）
     * @return true 表示呼叫端照常處理
     */
    public boolean admit(String name, String ek, String what, SocketAddress from) {
        String reason = check(name, ek);
        if (reason == null) {
            return true;
        }
        ChannelTls.Mode mode = ChannelTls.mode();
        if (mode == ChannelTls.Mode.ENFORCE) {
            log.warn("[Identity] Rejected {} from {}: {}", what, from, reason);
            return false;
        }
        log.warn("[Identity] Would reject (channelTls={}) {} from {}: {}", mode.name().toLowerCase(), what, from, reason);
        return true;
    }

    /** 名稱目前綁定的 EK（沒有時為 null） */
    public String boundEk(String name) {
        return name == null ? null : ekByName.get(name);
    }

    /** 寫到暫存檔再換名，寫到一半當機也不會留下壞檔 */
    private void save() {
        if (file == null) {
            return;
        }
        try {
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(tmp, new JSONObject(new TreeMap<>(ekByName)).toString(2));
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception e) {
            log.warn("[Identity] Cannot save name bindings to {}: {}", file, e.getMessage());
        }
    }

    /** 測試用：清空記憶體、不再寫檔（模擬重啟） */
    synchronized void reset() {
        ekByName.clear();
        file = null;
    }
}
