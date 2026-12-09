package org.gslab.task;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * broker 等每一輪任務結果最多等多久（秒）。節點在線但一直不回 TaskFinishMessage 時，時間到就把它當成失敗，
 * 讓 broker 繼續處理之後的請求（請求是依序處理的，一個卡住後面全部排隊）。
 *
 * <p>env.json {@code HiBAService} 區塊（都可以不設）：
 * <ul>
 * <li>{@code taskTimeoutSec}：預設值（沒設時 {@value #DEFAULT_SEC} 秒）</li>
 * <li>{@code taskTimeoutSecByService}：各服務的值，例如 {@code {"trainDeepModel": 7200}}；0 或負數＝不限時（舊行為）</li>
 * </ul>
 * 優先順序：env.json 的服務設定 → 程式內建的服務設定（{@link #BUILTIN}）→ env.json 的預設值 → {@value #DEFAULT_SEC}。
 */
public final class TaskTimeouts {

    private static final Logger logger = LoggerFactory.getLogger(TaskTimeouts.class);

    static final int DEFAULT_SEC = 300;

    /** 需要比較久的服務（節點的 env.json 不會自動更新，所以預設值寫在程式裡） */
    static final Map<String, Integer> BUILTIN = Map.of("trainDeepModel", 3600, "getModel", 600);

    private static volatile TaskTimeouts instance;

    private final int defaultSec;
    private final Map<String, Integer> perService;

    TaskTimeouts(int defaultSec, Map<String, Integer> perService) {
        this.defaultSec = defaultSec;
        this.perService = Map.copyOf(perService);
    }

    public static TaskTimeouts get() {
        TaskTimeouts t = instance;
        if (t == null) {
            synchronized (TaskTimeouts.class) {
                if (instance == null) {
                    instance = load(Path.of("./env.json"));
                }
                t = instance;
            }
        }
        return t;
    }

    static TaskTimeouts load(Path envJson) {
        int def = DEFAULT_SEC;
        Map<String, Integer> per = new HashMap<>();
        try {
            JSONObject block = new JSONObject(Files.readString(envJson)).optJSONObject("HiBAService");
            if (block != null) {
                def = block.optInt("taskTimeoutSec", DEFAULT_SEC);
                JSONObject by = block.optJSONObject("taskTimeoutSecByService");
                if (by != null) {
                    for (String k : by.keySet()) {
                        if (by.opt(k) instanceof Number n) {
                            per.put(k, n.intValue());
                        }
                    }
                }
            }
        } catch (Exception e) {
            logger.atWarn().log("Cannot read task timeouts from {} ({}); using defaults", envJson, e.getMessage());
        }
        return new TaskTimeouts(def, per);
    }

    /** @return 毫秒；0 表示不限時 */
    public long timeoutMs(String serviceName) {
        Integer sec = serviceName == null ? null : perService.get(serviceName);
        if (sec == null && serviceName != null) {
            sec = BUILTIN.get(serviceName);
        }
        if (sec == null) {
            sec = defaultSec;
        }
        return sec <= 0 ? 0 : sec * 1000L;
    }
}
