package org.gslab.sdns;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** broker 等每一輪結果的時限與取消（假時鐘，不會真的等） */
class AwaitResultsTest {

    private final AtomicLong clock = new AtomicLong(1_000_000);
    private final List<Long> sleeps = new ArrayList<>();

    private DistributionThreadExecutor.Sleeper sleeper() {
        return ms -> {
            sleeps.add(ms);
            clock.addAndGet(ms);
        };
    }

    @Test
    @DisplayName("節點一直不回：時間到回傳 timeout，不會永遠等")
    void timesOut() throws Exception {
        long deadline = clock.get() + 3_500;
        String stop = DistributionThreadExecutor.awaitResults(
                () -> 2, () -> 1, deadline, () -> false, () -> {}, clock::get, sleeper());
        assertThat(stop).isEqualTo(DistributionThreadExecutor.STOP_TIMEOUT);
        assertThat(clock.get()).isEqualTo(deadline);
        assertThat(sleeps).containsExactly(1000L, 1000L, 1000L, 500L);
    }

    @Test
    @DisplayName("結果到齊就回傳 null")
    void allResults() throws Exception {
        AtomicInteger results = new AtomicInteger();
        String stop = DistributionThreadExecutor.awaitResults(
                () -> 3, results::get, clock.get() + 60_000, () -> false, results::incrementAndGet, clock::get,
                sleeper());
        assertThat(stop).isNull();
        assertThat(results.get()).isEqualTo(3);
    }

    @Test
    @DisplayName("取消：下一次檢查就停止")
    void cancelled() throws Exception {
        AtomicBoolean cancel = new AtomicBoolean();
        AtomicInteger polls = new AtomicInteger();
        String stop = DistributionThreadExecutor.awaitResults(
                () -> 1, () -> 0, 0, cancel::get, () -> {
                    if (polls.incrementAndGet() == 3) {
                        cancel.set(true);
                    }
                }, clock::get, sleeper());
        assertThat(stop).isEqualTo(DistributionThreadExecutor.STOP_CANCELLED);
        assertThat(sleeps).hasSize(2);
    }

    @Test
    @DisplayName("節點斷線（分派數量變少）也會結束等待")
    void disconnectShrinksDistributed() throws Exception {
        AtomicInteger distributed = new AtomicInteger(2);
        String stop = DistributionThreadExecutor.awaitResults(
                distributed::get, () -> 1, 0, () -> false, () -> {
                    if (sleeps.size() == 2) {
                        distributed.set(1);
                    }
                }, clock::get, sleeper());
        assertThat(stop).isNull();
        assertThat(sleeps).hasSize(2);
    }

    @Test
    @DisplayName("deadline 0：不限時（舊行為），只靠結果或取消結束")
    void noDeadline() throws Exception {
        AtomicInteger results = new AtomicInteger();
        String stop = DistributionThreadExecutor.awaitResults(
                () -> 1, results::get, 0, () -> false, () -> {
                    if (sleeps.size() == 500) {
                        results.set(1);
                    }
                }, clock::get, sleeper());
        assertThat(stop).isNull();
        assertThat(sleeps).hasSize(500).allMatch(ms -> ms == 1000L);
    }
}
