package org.gslab.admin;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 操作者在自己的節點下管理指令：{@code POST http://localhost:8092/admin}（只接受本機，呼叫端已檢查）。
 *
 * <pre>
 * {"target": "*" 或 目標 EK（至少前 16 字）, "op": "status|log|getfile|restart",
 *  "args": {"grep": "...", "lines": "20"} 或 {"fileName": "..."}, "waitSec": 15}
 * </pre>
 * 回傳 {@code {"commandId", "results": [每台一個], "notes": [沒有回覆的相鄰節點]}}。
 */
@Slf4j
public final class AdminHttp {

    static final int DEFAULT_WAIT_SEC = 15;
    static final int MAX_WAIT_SEC = 120;

    private AdminHttp() {}

    public static boolean isAdminPath(String uri) {
        return uri != null && (uri.equals("/admin") || uri.startsWith("/admin?") || uri.startsWith("/admin/"));
    }

    /** 讀出請求內容後在背景執行（會等結果），完成後回覆並關閉連線 */
    public static void handle(ChannelHandlerContext ctx, FullHttpRequest request) {
        if (!request.method().equals(HttpMethod.POST)) {
            send(ctx, HttpResponseStatus.METHOD_NOT_ALLOWED, error("use POST"));
            return;
        }
        String body = request.content().toString(UTF_8); // request 在這個方法回傳後就會被釋放，先讀出來
        CompletableFuture.runAsync(() -> {
            try {
                JSONObject in = new JSONObject(body.isBlank() ? "{}" : body);
                String target = in.optString("target", "").trim();
                String op = in.optString("op", "").trim();
                Map<String, String> args = new TreeMap<>();
                JSONObject a = in.optJSONObject("args");
                if (a != null) {
                    for (String k : a.keySet()) {
                        args.put(k, String.valueOf(a.get(k)));
                    }
                }
                int def = "getfile".equals(op) ? 60 : DEFAULT_WAIT_SEC;
                int waitSec = Math.max(1, Math.min(MAX_WAIT_SEC, in.optInt("waitSec", def)));
                AdminService.Collected c = AdminService.get().issue(target, op, args, waitSec * 1000L);
                JSONObject out = new JSONObject();
                out.put("commandId", c.commandId());
                JSONArray results = new JSONArray();
                for (String r : c.results()) {
                    results.put(new JSONObject(r));
                }
                out.put("results", results);
                out.put("notes", new JSONArray(c.notes()));
                send(ctx, HttpResponseStatus.OK, out);
            } catch (IllegalArgumentException e) {
                send(ctx, HttpResponseStatus.BAD_REQUEST, error(e.getMessage()));
            } catch (Exception e) {
                log.warn("[Admin] /admin failed: {}", e.toString());
                send(ctx, HttpResponseStatus.INTERNAL_SERVER_ERROR, error(e.getMessage()));
            }
        }, AdminService.get().executor()); // 不用 common pool：這裡會阻塞到收齊結果
    }

    private static JSONObject error(String message) {
        return new JSONObject().put("error", message == null ? "error" : message);
    }

    private static void send(ChannelHandlerContext ctx, HttpResponseStatus status, JSONObject json) {
        byte[] bytes = json.toString(2).getBytes(UTF_8);
        FullHttpResponse resp = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, status, Unpooled.wrappedBuffer(bytes));
        resp.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/json; charset=UTF-8");
        resp.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, bytes.length);
        ctx.writeAndFlush(resp).addListener(ChannelFutureListener.CLOSE);
    }
}
