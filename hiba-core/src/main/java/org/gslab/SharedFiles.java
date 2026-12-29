package org.gslab;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.gslab.configuration.ServiceConfiguration;
import org.json.JSONArray;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 分享的檔案（./files）有增減時自動更新清單並通知 broker，不用重新啟動 HiBA。
 *
 * <p>以前只在啟動時讀一次，之後放進去的檔案一直是 File not found。
 * 新檔案要連續兩次掃描大小和修改時間都相同才公告，還在複製的檔案不會被讀到一半。
 */
final class SharedFiles {

    private static final Logger logger = LoggerFactory.getLogger(SharedFiles.class);
    static final String KEY = "fileName";
    private static final long INTERVAL_MS = 10_000;

    private final File dir;
    private final Map<String, Object> resource;
    private final List<ServiceConfiguration> configs;
    private final Runnable notifyBroker;
    /** 不是從資料夾掃到的檔名（service.json 裡寫的），一直保留 */
    private final Set<String> fixed = new LinkedHashSet<>();
    private Set<String> announced;
    /** 檔名 → 上次看到的「大小:修改時間」 */
    private Map<String, String> seen;

    SharedFiles(File dir, Map<String, Object> resource, List<ServiceConfiguration> configs, Runnable notifyBroker) {
        this.dir = dir;
        this.resource = resource;
        this.configs = List.copyOf(configs);
        this.notifyBroker = notifyBroker;
        this.seen = list(dir);
        if (seen == null) {
            seen = new HashMap<>();
        }
        announced = new TreeSet<>();
        if (resource.get(KEY) instanceof List<?> names) {
            for (Object n : names) {
                (seen.containsKey(String.valueOf(n)) ? announced : fixed).add(String.valueOf(n));
            }
        }
    }

    void start() {
        Thread t = new Thread(() -> {
            while (true) {
                try {
                    Thread.sleep(INTERVAL_MS);
                    scan();
                } catch (InterruptedException e) {
                    return;
                } catch (RuntimeException e) {
                    logger.atWarn().setCause(e).log("Cannot refresh the shared file list");
                }
            }
        }, "shared-files");
        t.setDaemon(true);
        t.start();
    }

    /** @return true 表示清單有變，已經更新並通知 broker */
    boolean scan() {
        Map<String, String> now = list(dir);
        if (now == null) {
            return false; // 暫時讀不到資料夾：保留原本的清單
        }
        Set<String> next = new TreeSet<>();
        for (Map.Entry<String, String> e : now.entrySet()) {
            // 已公告的檔案被改寫時繼續列著；新的要等內容不再變動
            if (announced.contains(e.getKey()) || e.getValue().equals(seen.get(e.getKey()))) {
                next.add(e.getKey());
            }
        }
        seen = now;
        if (next.equals(announced)) {
            return false;
        }
        Set<String> added = new TreeSet<>(next);
        added.removeAll(announced);
        Set<String> removed = new TreeSet<>(announced);
        removed.removeAll(next);
        announced = next;

        Set<String> all = new LinkedHashSet<>(fixed);
        all.addAll(next);
        // 整份換掉而不是改原本的 List：其他執行緒可能正在讀它。getAllResource 需要 ArrayList
        for (ServiceConfiguration c : configs) {
            c.getResources().put(KEY, new JSONArray(all));
        }
        resource.put(KEY, new ArrayList<>(all));
        logger.atInfo().log("Shared files changed: added {}, removed {}", added, removed);
        notifyBroker.run();
        return true;
    }

    /** 資料夾裡的檔案（不含子目錄）；讀不到時回 null */
    private static Map<String, String> list(File dir) {
        File[] files = dir.listFiles(File::isFile);
        if (files == null) {
            return null;
        }
        Map<String, String> out = new HashMap<>();
        for (File f : files) {
            out.put(f.getName(), f.length() + ":" + f.lastModified());
        }
        return out;
    }
}
