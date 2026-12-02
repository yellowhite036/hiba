package org.gslab.security;

import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.handler.ssl.OptionalSslHandler;
import io.netty.handler.ssl.SslHandler;
import io.netty.handler.ssl.SslHandshakeCompletionEvent;
import java.nio.channels.ClosedChannelException;
import java.security.cert.Certificate;
import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.gslab.message_hiba.TlsIdentityProof;

/**
 * 每條連線一個：TLS 握手完成後送出本機的 TPM 聲明，並確認對方的聲明（見 {@link ChannelTls}）。
 *
 * <ul>
 * <li>確認對方之前，應用層要送的訊息先暫存，確認後才送出：避免中間人用自己的 TLS 金鑰接住連線、
 *     在身分確認前就拿到明文。</li>
 * <li>明文連線（舊版節點、accept 模式的用戶端）不做任何事，直接放行。</li>
 * <li>確認失敗：enforce 斷線；其他模式寫 log 後放行。</li>
 * </ul>
 * 放在解碼器之後、TPM 驗證之前：聲明本身不經過 TPM 訊息簽章（它自己就有 TPM 簽章）。
 */
@Slf4j
public class TlsIdentityHandler extends ChannelDuplexHandler {

    static final long PROOF_TIMEOUT_MS = 10_000;

    private record Pending(Object msg, ChannelPromise promise) {}

    private final ChannelTls.Mode mode;
    private final Queue<Pending> pending = new ArrayDeque<>();
    /** 應用層的訊息可以直接送出（明文連線，或對方身分已確認／確認失敗但不強制） */
    private boolean released;
    /** 對方的聲明已處理（通過或失敗） */
    private boolean peerDone;
    private boolean proofSent;
    private ScheduledFuture<?> timeout;

    TlsIdentityHandler(ChannelTls.Mode mode) {
        this.mode = mode;
    }

    @Override
    public void channelActive(ChannelHandlerContext ctx) throws Exception {
        if (!hasTls(ctx) && !undecided(ctx)) {
            release(ctx); // 明文連線
        }
        super.channelActive(ctx);
    }

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
        if (evt instanceof SslHandshakeCompletionEvent e) {
            if (e.isSuccess()) {
                sendProof(ctx);
                timeout = ctx.executor()
                        .schedule(
                                () -> {
                                    if (!peerDone) {
                                        fail(ctx, "no identity proof within " + PROOF_TIMEOUT_MS / 1000 + " s");
                                    }
                                },
                                PROOF_TIMEOUT_MS,
                                TimeUnit.MILLISECONDS);
            } else {
                log.warn("[TLS] Handshake with {} failed: {}", ctx.channel().remoteAddress(), rootMessage(e.cause()));
            }
        }
        super.userEventTriggered(ctx, evt);
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
        if (!hasTls(ctx)) {
            // 明文連線（伺服器端 accept／prefer 收到舊版或明文的用戶端）
            if (!released) {
                release(ctx);
            }
            ctx.fireChannelRead(msg);
            return;
        }
        if (peerDone) {
            if (msg instanceof TlsIdentityProof) {
                return; // 重複的聲明，忽略
            }
            ctx.fireChannelRead(msg);
            return;
        }
        if (msg instanceof TlsIdentityProof proof) {
            String reason = ChannelTls.verify(proof, peerCertificate(ctx));
            if (reason == null && isClient(ctx)) {
                // 知道要連的是哪一台時，必須是那一台（反向通道的 port、CrossSite.upperBrokerEks，C2b）
                reason = PeerPins.check(ctx.channel().remoteAddress(), proof.getEk());
            }
            if (reason == null) {
                peerDone = true;
                cancelTimeout();
                ctx.channel().attr(ChannelTls.TLS_PEER_EK).set(proof.getEk());
                if (ChannelTls.firstTime(proof.getEk())) {
                    log.info(
                            "[TLS] Verified peer {} as EK {} (TLS key {})",
                            ctx.channel().remoteAddress(),
                            FileTransferAuth.shortId(proof.getEk()),
                            ChannelTls.shortHash(proof.getTlsKeySha256()));
                } else {
                    log.debug("[TLS] Verified peer {} as EK {}", ctx.channel().remoteAddress(), proof.getEk());
                }
                release(ctx);
            } else {
                fail(ctx, reason);
            }
            return;
        }
        // 對方沒先送聲明就送訊息
        fail(ctx, "received " + msg.getClass().getSimpleName() + " before the identity proof");
        if (ctx.channel().isActive()) {
            ctx.fireChannelRead(msg);
        }
    }

    @Override
    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
        if (released || msg instanceof TlsIdentityProof) {
            ctx.write(msg, promise);
        } else {
            pending.add(new Pending(msg, promise));
        }
    }

    @Override
    public void flush(ChannelHandlerContext ctx) throws Exception {
        if (released || proofSent) {
            ctx.flush();
        }
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        cancelTimeout();
        failPending(new ClosedChannelException());
        super.channelInactive(ctx);
    }

    @Override
    public void handlerRemoved(ChannelHandlerContext ctx) {
        cancelTimeout();
        failPending(new ClosedChannelException());
    }

    /**
     * TLS 錯誤（例如 enforce 時明文用戶端連進來的 NotSslRecordException）已由握手失敗事件寫了一行 log，
     * 這裡直接關閉，不再把整段堆疊傳到 pipeline 尾端。
     */
    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
        Throwable c = cause instanceof io.netty.handler.codec.DecoderException && cause.getCause() != null
                ? cause.getCause()
                : cause;
        if (c instanceof javax.net.ssl.SSLException) {
            log.debug("[TLS] Closing {}: {}", ctx.channel().remoteAddress(), c.toString());
            ctx.close();
            return;
        }
        super.exceptionCaught(ctx, cause);
    }

    // -------------------------------------------------------------------------

    private void sendProof(ChannelHandlerContext ctx) {
        if (proofSent) {
            return;
        }
        proofSent = true;
        TlsIdentityProof own = ChannelTls.ownProof();
        if (own == null) {
            own = new TlsIdentityProof(null, null, 0, 0, null);
        }
        ctx.writeAndFlush(own);
    }

    private void fail(ChannelHandlerContext ctx, String reason) {
        if (peerDone) {
            return;
        }
        peerDone = true;
        cancelTimeout();
        if (mode == ChannelTls.Mode.ENFORCE) {
            log.warn("[TLS] Rejected {}: {}", ctx.channel().remoteAddress(), reason);
            failPending(new SecurityException("TLS identity not verified: " + reason));
            ctx.close();
        } else {
            log.warn("[TLS] Would reject (channelTls={}) {}: {}",
                    mode.name().toLowerCase(), ctx.channel().remoteAddress(), reason);
            release(ctx);
        }
    }

    private void release(ChannelHandlerContext ctx) {
        released = true;
        boolean any = false;
        Pending p;
        while ((p = pending.poll()) != null) {
            ctx.write(p.msg(), p.promise());
            any = true;
        }
        if (any) {
            ctx.flush();
        }
    }

    private void failPending(Throwable cause) {
        Pending p;
        while ((p = pending.poll()) != null) {
            io.netty.util.ReferenceCountUtil.release(p.msg());
            p.promise().tryFailure(cause);
        }
    }

    private void cancelTimeout() {
        if (timeout != null) {
            timeout.cancel(false);
            timeout = null;
        }
    }

    private static boolean hasTls(ChannelHandlerContext ctx) {
        return ctx.pipeline().get(SslHandler.class) != null;
    }

    /** 這條連線是本機連出去的 */
    private static boolean isClient(ChannelHandlerContext ctx) {
        SslHandler ssl = ctx.pipeline().get(SslHandler.class);
        return ssl != null && ssl.engine().getUseClientMode();
    }

    /** 伺服器端還沒判斷出對方是明文或 TLS */
    private static boolean undecided(ChannelHandlerContext ctx) {
        return ctx.pipeline().get(OptionalSslHandler.class) != null;
    }

    private static Certificate peerCertificate(ChannelHandlerContext ctx) {
        try {
            Certificate[] certs = ctx.pipeline().get(SslHandler.class).engine().getSession().getPeerCertificates();
            return certs.length > 0 ? certs[0] : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static String rootMessage(Throwable t) {
        while (t != null && t.getCause() != null) {
            t = t.getCause();
        }
        String s = t == null ? "" : t.toString();
        // NotSslRecordException 會附上整段明文的 hex，只留開頭
        return s.length() > 160 ? s.substring(0, 160) + "…" : s;
    }
}
