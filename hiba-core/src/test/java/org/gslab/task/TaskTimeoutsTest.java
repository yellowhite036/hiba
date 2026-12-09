package org.gslab.task;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TaskTimeoutsTest {

    @TempDir
    Path dir;

    @Test
    @DisplayName("沒有設定：預設 300 秒，內建的長任務用較長的時限")
    void defaults() throws Exception {
        Path env = dir.resolve("env.json");
        Files.writeString(env, "{\"HiBANetwork\":{}}");
        TaskTimeouts t = TaskTimeouts.load(env);
        assertThat(t.timeoutMs("getFile")).isEqualTo(300_000);
        assertThat(t.timeoutMs("trainDeepModel")).isEqualTo(3_600_000);
        assertThat(t.timeoutMs("getModel")).isEqualTo(600_000);
        assertThat(t.timeoutMs(null)).isEqualTo(300_000);
    }

    @Test
    @DisplayName("env.json 的設定優先；0 表示不限時")
    void envOverrides() throws Exception {
        Path env = dir.resolve("env.json");
        Files.writeString(env, "{\"HiBAService\":{\"taskTimeoutSec\":60,"
                + "\"taskTimeoutSecByService\":{\"trainDeepModel\":7200,\"getFile\":0,\"bad\":\"x\"}}}");
        TaskTimeouts t = TaskTimeouts.load(env);
        assertThat(t.timeoutMs("trainDeepModel")).isEqualTo(7_200_000);
        assertThat(t.timeoutMs("getFile")).isZero();
        assertThat(t.timeoutMs("getModel")).isEqualTo(600_000); // 內建值仍優先於 env 的預設值
        assertThat(t.timeoutMs("other")).isEqualTo(60_000);
        assertThat(t.timeoutMs("bad")).isEqualTo(60_000);
    }

    @Test
    @DisplayName("env.json 不存在或格式錯誤：用預設值")
    void missingFile() {
        TaskTimeouts t = TaskTimeouts.load(dir.resolve("nope.json"));
        assertThat(t.timeoutMs("getFile")).isEqualTo(300_000);
        assertThat(new TaskTimeouts(-1, Map.of()).timeoutMs("x")).isZero();
    }
}
