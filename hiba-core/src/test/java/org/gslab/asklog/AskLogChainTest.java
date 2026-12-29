package org.gslab.asklog;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import org.json.JSONObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

/** 對真的合約測試：要先在本機測試鏈（anvil）部署，再設定 ASKLOG_RPC、ASKLOG_CONTRACT、ASKLOG_WALLET_DIR（已綁定的錢包） */
@EnabledIfEnvironmentVariable(named = "ASKLOG_RPC", matches = "http://127\\.0\\.0\\.1:\\d+")
class AskLogChainTest {

    @TempDir
    Path dir;

    private AskLogChain chain(Path wallet) {
        return new AskLogChain(System.getenv("ASKLOG_RPC"), System.getenv("ASKLOG_CONTRACT"), wallet);
    }

    private static String state(AskLog log, String answer) throws Exception {
        return log.verify(AskLog.ANSWERED, "0123456789abcdef", "有幾張發票", answer, "[]").getString("state");
    }

    @Test
    @DisplayName("寫入測試鏈、讀回對照；沒有綁定的錢包會被合約拒絕")
    void realContract() throws Exception {
        AskLog log = new AskLog(dir.resolve("a.db"), chain(Path.of(System.getenv("ASKLOG_WALLET_DIR"))));
        log.add(AskLog.ANSWERED, "0123456789abcdef", "NewNode-141（經 HiBA）", 0, 1_800_000_000_000L, "有幾張發票", "12 張", "[]");
        for (int i = 0; i < 20 && !state(log, "12 張").equals("ok"); i++) {
            log.sendNext();
            Thread.sleep(500);
        }
        assertThat(state(log, "12 張")).isEqualTo("ok");
        assertThat(state(log, "13 張")).isEqualTo("changed");

        AskLog stranger = new AskLog(dir.resolve("b.db"), chain(dir));
        stranger.add(AskLog.ANSWERED, "0123456789abcdef", "x", 0, 1, "有幾張發票", "12 張", "[]");
        stranger.sendNext();
        JSONObject v = stranger.verify(AskLog.ANSWERED, "0123456789abcdef", "有幾張發票", "12 張", "[]");
        assertThat(v.getString("reason")).contains("not an active device wallet");
    }
}
