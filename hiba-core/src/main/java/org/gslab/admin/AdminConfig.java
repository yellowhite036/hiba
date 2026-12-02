package org.gslab.admin;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.gslab.security.PeerPins;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * env.json 的 {@code Management} 區塊（管理服務第一版）：
 *
 * <pre>
 * "Management": {
 *     "operators": ["621EB343B8E83413…"],   // 可以下管理指令的節點 EK（至少前 16 字）；空的＝不接受任何管理指令
 *     "allowRestart": true                  // 是否接受 restart（預設 true）
 * }
 * </pre>
 * 節點的 env.json 不會被自動更新覆蓋，所以沒有這個區塊時管理服務停用（只轉送，不執行）。
 */
@Slf4j
public final class AdminConfig {

    private static volatile AdminConfig current;

    final List<String> operators;
    final boolean allowRestart;

    AdminConfig(List<String> operators, boolean allowRestart) {
        this.operators = List.copyOf(operators);
        this.allowRestart = allowRestart;
    }

    static AdminConfig get() {
        AdminConfig c = current;
        if (c == null) {
            synchronized (AdminConfig.class) {
                if (current == null) {
                    current = load("./env.json");
                }
                c = current;
            }
        }
        return c;
    }

    /** 測試用 */
    static void set(AdminConfig c) {
        current = c;
    }

    static AdminConfig load(String envJsonPath) {
        JSONObject block = null;
        try {
            block = new JSONObject(Files.readString(Path.of(envJsonPath))).optJSONObject("Management");
        } catch (Exception e) {
            log.warn("[Admin] Cannot read {}: {}", envJsonPath, e.getMessage());
        }
        List<String> ops = new ArrayList<>();
        boolean restart = true;
        if (block != null) {
            JSONArray arr = block.optJSONArray("operators");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    String ek = arr.optString(i, "").trim();
                    if (ek.length() >= PeerPins.MIN_PIN_LENGTH) {
                        ops.add(ek);
                    } else if (!ek.isEmpty()) {
                        log.warn("[Admin] Management.operators entry '{}' is too short (need at least {} characters), ignored",
                                ek, PeerPins.MIN_PIN_LENGTH);
                    }
                }
            }
            restart = block.optBoolean("allowRestart", true);
        }
        AdminConfig c = new AdminConfig(ops, restart);
        if (ops.isEmpty()) {
            log.info("[Admin] Management service: no operators configured, commands are relayed but not executed");
        } else {
            log.info("[Admin] Management service: operators={}, allowRestart={}", ops, restart);
        }
        return c;
    }

    boolean isOperator(String ek) {
        if (ek == null || ek.isBlank()) {
            return false;
        }
        for (String o : operators) {
            if (PeerPins.matches(o, ek)) {
                return true;
            }
        }
        return false;
    }
}
