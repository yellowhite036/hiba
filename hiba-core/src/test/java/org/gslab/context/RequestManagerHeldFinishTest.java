package org.gslab.context;

import static org.assertj.core.api.Assertions.assertThat;

import io.netty.channel.embedded.EmbeddedChannel;
import org.gslab.model.RequestId;
import org.junit.jupiter.api.Test;

/** 結果比請求節點的等待連線（WaitingRequestMessage）先好時，先留著、等待連線登記時補送 */
class RequestManagerHeldFinishTest {

    private final RequestManager manager = new RequestManager();
    private final RequestId id = RequestId.of("f9d091ee-b68b-40a3-a456-36d7ea2a06e4");

    @Test
    void resultBeforeWaiterIsHeldAndHandedToTheWaiter() {
        Object finish = "finish";
        assertThat(manager.waiterOrHold(id, finish)).isNull(); // 等待連線還沒到 → 留著
        assertThat(manager.heldFinishCount()).isEqualTo(1);

        EmbeddedChannel waiter = new EmbeddedChannel();
        assertThat(manager.registerWaiterOrTakeHeld(id, waiter)).isSameAs(finish); // 登記時拿到結果
        assertThat(manager.getWaiterChannel(id)).isNull(); // 已經送了，不再登記
        assertThat(manager.heldFinishCount()).isZero();
    }

    @Test
    void waiterBeforeResultGetsTheChannel() {
        EmbeddedChannel waiter = new EmbeddedChannel();
        assertThat(manager.registerWaiterOrTakeHeld(id, waiter)).isNull();
        assertThat(manager.waiterOrHold(id, "finish")).isSameAs(waiter);
        assertThat(manager.heldFinishCount()).isZero();
    }

    @Test
    void otherRequestsAreNotAffected() {
        manager.waiterOrHold(id, "finish");
        assertThat(manager.registerWaiterOrTakeHeld(RequestId.of("55021864-e273-4936-8c0f-dd9cd15c6aac"), new EmbeddedChannel())).isNull();
        assertThat(manager.heldFinishCount()).isEqualTo(1);
    }

    @Test
    void awaitWaiterWaitsForRemoteRequester() throws Exception {
        manager.expectWaiter(id);
        EmbeddedChannel waiter = new EmbeddedChannel();
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(300);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            manager.registerWaiterOrTakeHeld(id, waiter); // 等待連線晚一點才到
        });
        t.start();
        assertThat(manager.awaitWaiter(id, 3_000)).isSameAs(waiter);
        t.join();
    }

    @Test
    void awaitWaiterDoesNotWaitForLocalRequests() throws Exception {
        long start = System.currentTimeMillis();
        assertThat(manager.awaitWaiter(id, 3_000)).isNull(); // 沒有 expectWaiter：本機請求，不等
        assertThat(System.currentTimeMillis() - start).isLessThan(500);
    }

    @Test
    void awaitWaiterGivesUp() throws Exception {
        manager.expectWaiter(id);
        long start = System.currentTimeMillis();
        assertThat(manager.awaitWaiter(id, 300)).isNull();
        assertThat(System.currentTimeMillis() - start).isGreaterThanOrEqualTo(300);
        assertThat(manager.awaitWaiter(id, 3_000)).isNull(); // 只等一次
    }
}
