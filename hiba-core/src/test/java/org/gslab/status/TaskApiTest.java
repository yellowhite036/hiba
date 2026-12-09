package org.gslab.status;

import static org.assertj.core.api.Assertions.assertThat;

import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import java.util.List;
import org.gslab.task.TaskTracker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** GET /api/tasks、GET /api/task/&lt;id&gt;、POST /api/task/&lt;id&gt;/cancel */
class TaskApiTest {

    private final TaskTracker t = TaskTracker.get();

    @BeforeEach
    void setUp() {
        t.reset();
        t.setQueueSupplier(() -> List.of("q1"));
        t.begin("r1", "getFile", "getFile", 300_000);
    }

    @AfterEach
    void tearDown() {
        t.reset();
    }

    private NodeStatusHttp.ApiReply call(HttpMethod m, String path, boolean local) {
        return NodeStatusHttp.taskApi(m, path, local, t);
    }

    @Test
    @DisplayName("列表與單筆查詢")
    void get() {
        NodeStatusHttp.ApiReply all = call(HttpMethod.GET, "/api/tasks", false);
        assertThat(all.status()).isEqualTo(HttpResponseStatus.OK);
        assertThat(all.body().getJSONObject("current").getString("requestId")).isEqualTo("r1");
        assertThat(all.body().has("node")).isTrue();

        assertThat(call(HttpMethod.GET, "/api/task/r1", false).body().getString("where")).isEqualTo("current");
        assertThat(call(HttpMethod.GET, "/api/task/q1", false).body().getString("state")).isEqualTo("queued");
        assertThat(call(HttpMethod.GET, "/api/task/zz", false).status()).isEqualTo(HttpResponseStatus.NOT_FOUND);
        assertThat(call(HttpMethod.POST, "/api/tasks", true).status())
                .isEqualTo(HttpResponseStatus.METHOD_NOT_ALLOWED);
    }

    @Test
    @DisplayName("取消只接受本機；不認得的回 404")
    void cancel() {
        assertThat(call(HttpMethod.POST, "/api/task/r1/cancel", false).status())
                .isEqualTo(HttpResponseStatus.FORBIDDEN);
        assertThat(t.isCancelRequested("r1")).isFalse();
        assertThat(call(HttpMethod.GET, "/api/task/r1/cancel", true).status())
                .isEqualTo(HttpResponseStatus.METHOD_NOT_ALLOWED);

        NodeStatusHttp.ApiReply ok = call(HttpMethod.POST, "/api/task/r1/cancel", true);
        assertThat(ok.status()).isEqualTo(HttpResponseStatus.ACCEPTED);
        assertThat(ok.body().getString("cancel")).isEqualTo("current");
        assertThat(t.isCancelRequested("r1")).isTrue();

        assertThat(call(HttpMethod.POST, "/api/task/q1/cancel", true).body().getString("cancel"))
                .isEqualTo("queued");
        assertThat(call(HttpMethod.POST, "/api/task/zz/cancel", true).status())
                .isEqualTo(HttpResponseStatus.NOT_FOUND);
        assertThat(call(HttpMethod.POST, "/api/task//cancel", true).status())
                .isEqualTo(HttpResponseStatus.NOT_FOUND);
        assertThat(call(HttpMethod.GET, "/api/task/a/b", true).status()).isEqualTo(HttpResponseStatus.NOT_FOUND);
    }
}
