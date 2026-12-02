package org.gslab.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.serialization.ClassResolvers;
import io.netty.handler.codec.serialization.ObjectDecoder;
import io.netty.handler.codec.serialization.ObjectEncoder;
import java.net.InetSocketAddress;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.cert.X509Certificate;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.gslab.message_hiba.TlsIdentityProof;
import org.gslab.sdns.HiBAInitial;
import org.gslab.tpm.TPMService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 節點連線的 TLS＋TPM 身分綁定（ChannelTls、TlsIdentityHandler） */
class ChannelTlsTest {

    static final String EK = "A".repeat(64);

    KeyPair tpmKey;
    NioEventLoopGroup group;

    @BeforeEach
    void setUp() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(2048);
        tpmKey = g.generateKeyPair();
        TPMService t = mock(TPMService.class);
        when(t.getEKFingerprint()).thenReturn(EK);
        when(t.sign(any())).thenAnswer(inv -> rsaSign(inv.getArgument(0)));
        ChannelTls.tpm = () -> t;
        ChannelTls.keyLookup = ek -> EK.equals(ek) ? Optional.of(tpmKey.getPublic()) : Optional.empty();
        ChannelTls.reset();
        group = new NioEventLoopGroup(2);
    }

    @AfterEach
    void tearDown() {
        ChannelTls.setMode(null);
        ChannelTls.reset();
        PeerPins.reset();
        ChannelTls.keyLookup = ek -> Optional.empty();
        ChannelTls.tpm = () -> HiBAInitial.tpmService;
        group.shutdownGracefully(0, 1, TimeUnit.SECONDS);
    }

    private byte[] rsaSign(byte[] data) throws Exception {
        Signature s = Signature.getInstance(TPMService.SIGNATURE_ALGORITHM);
        s.initSign(tpmKey.getPrivate());
        s.update(data);
        return s.sign();
    }

    // ---------------------------------------------------------------------
    // 聲明本身

    @Test
    @DisplayName("TPM 聲明：綁定這次的 TLS 公鑰，用鏈上公鑰驗證通過")
    void ownProofVerifies() {
        ChannelTls.Identity id = ChannelTls.current();
        assertThat(id).isNotNull();
        assertThat(id.proof().getEk()).isEqualTo(EK);
        assertThat(id.proof().getTlsKeySha256())
                .isEqualTo(ChannelTls.sha256Hex(id.certificate().getPublicKey().getEncoded()));
        assertThat(ChannelTls.verify(id.proof(), id.certificate())).isNull();
    }

    @Test
    @DisplayName("中間人：拿到別人的聲明，但出示自己的 TLS 憑證 → 公鑰不符")
    void relayedProofIsRejected() throws Exception {
        TlsIdentityProof victim = ChannelTls.current().proof();
        X509Certificate attackerCert = ChannelTls.create().certificate(); // 另一把 TLS 金鑰
        assertThat(ChannelTls.verify(victim, attackerCert)).contains("relayed proof");
    }

    @Test
    @DisplayName("未登記或已撤銷的 EK → 拒絕")
    void unregisteredEkIsRejected() {
        ChannelTls.keyLookup = ek -> Optional.empty();
        ChannelTls.Identity id = ChannelTls.current();
        assertThat(ChannelTls.verify(id.proof(), id.certificate())).contains("not registered or is revoked");
    }

    @Test
    @DisplayName("聲明被改（換成別的 EK）→ TPM 簽章不符")
    void tamperedProofIsRejected() {
        ChannelTls.Identity id = ChannelTls.current();
        TlsIdentityProof p = id.proof();
        TlsIdentityProof forged = new TlsIdentityProof(
                p.getEk(), p.getTlsKeySha256(), p.getIssuedAt(), p.getExpiresAt() + 3_600_000, p.getSignature());
        assertThat(ChannelTls.verify(forged, id.certificate())).contains("signature");
    }

    @Test
    @DisplayName("過期、沒有簽章（沒有 TPM）、沒有憑證 → 拒絕")
    void otherFailures() {
        ChannelTls.Identity id = ChannelTls.current();
        TlsIdentityProof p = id.proof();
        TlsIdentityProof expired = new TlsIdentityProof(p.getEk(), p.getTlsKeySha256(), 1, 2, p.getSignature());
        assertThat(ChannelTls.verify(expired, id.certificate())).contains("expired");
        TlsIdentityProof unsigned = new TlsIdentityProof(null, p.getTlsKeySha256(), p.getIssuedAt(), p.getExpiresAt(), null);
        assertThat(ChannelTls.verify(unsigned, id.certificate())).contains("unsigned");
        assertThat(ChannelTls.verify(p, null)).contains("no certificate");
        assertThat(ChannelTls.verify(null, id.certificate())).contains("no identity proof");
    }

    @Test
    @DisplayName("env.json：沒有設定 → accept；可設 off／prefer／enforce；看不懂 → accept")
    void parsesMode() {
        assertThat(ChannelTls.Mode.parse(null, ChannelTls.DEFAULT_MODE)).isEqualTo(ChannelTls.Mode.ACCEPT);
        assertThat(ChannelTls.Mode.parse("enforce", ChannelTls.DEFAULT_MODE)).isEqualTo(ChannelTls.Mode.ENFORCE);
        assertThat(ChannelTls.Mode.parse(" Prefer ", ChannelTls.DEFAULT_MODE)).isEqualTo(ChannelTls.Mode.PREFER);
        assertThat(ChannelTls.Mode.parse("tls-please", ChannelTls.DEFAULT_MODE)).isEqualTo(ChannelTls.Mode.ACCEPT);
        assertThat(ChannelTls.Mode.ACCEPT.clientUsesTls()).isFalse();
        assertThat(ChannelTls.Mode.PREFER.clientUsesTls()).isTrue();
    }

    // ---------------------------------------------------------------------
    // 實際連線（本機 loopback）：伺服器與用戶端各自依模式組 pipeline

    /** 伺服器把收到的字串加上「echo:」回傳，並回報這條連線確認到的對方 EK */
    private Channel startServer(ChannelTls.Mode mode, AtomicReference<String> serverSawEk) throws Exception {
        return new ServerBootstrap()
                .group(group)
                .channel(NioServerSocketChannel.class)
                .childHandler(new ChannelInitializer<>() {
                    @Override
                    protected void initChannel(Channel ch) {
                        ch.pipeline().addLast(new ObjectEncoder());
                        ch.pipeline().addLast(new ObjectDecoder(ClassResolvers.weakCachingConcurrentResolver(null)));
                        ChannelTls.installIdentityCheck(ch.pipeline(), mode);
                        ch.pipeline().addLast(new SimpleChannelInboundHandler<String>() {
                            @Override
                            protected void channelRead0(ChannelHandlerContext ctx, String msg) {
                                serverSawEk.set(ctx.channel().attr(ChannelTls.TLS_PEER_EK).get());
                                ctx.writeAndFlush("echo:" + msg);
                            }
                        });
                        ChannelTls.installServer(ch.pipeline(), mode);
                    }
                })
                .bind(new InetSocketAddress("127.0.0.1", 0))
                .sync()
                .channel();
    }

    /** 用戶端一連上就送 "hello"（和 HiBA 一樣在 channelActive 就寫），回傳收到的回覆 */
    private String call(ChannelTls.Mode mode, Channel server, AtomicReference<String> clientSawEk) throws Exception {
        CompletableFuture<String> reply = new CompletableFuture<>();
        Channel c = new Bootstrap()
                .group(group)
                .channel(NioSocketChannel.class)
                .handler(new ChannelInitializer<>() {
                    @Override
                    protected void initChannel(Channel ch) {
                        ch.pipeline().addLast(new ObjectEncoder());
                        ch.pipeline().addLast(new ObjectDecoder(ClassResolvers.weakCachingConcurrentResolver(null)));
                        ChannelTls.installIdentityCheck(ch.pipeline(), mode);
                        ch.pipeline().addLast(new SimpleChannelInboundHandler<String>() {
                            @Override
                            public void channelActive(ChannelHandlerContext ctx) throws Exception {
                                ctx.writeAndFlush("hello");
                                super.channelActive(ctx);
                            }

                            @Override
                            protected void channelRead0(ChannelHandlerContext ctx, String msg) {
                                clientSawEk.set(ctx.channel().attr(ChannelTls.TLS_PEER_EK).get());
                                reply.complete(msg);
                            }

                            @Override
                            public void channelInactive(ChannelHandlerContext ctx) {
                                reply.complete(null);
                            }
                        });
                        ChannelTls.installClient(ch.pipeline(), mode);
                    }
                })
                .connect(server.localAddress())
                .sync()
                .channel();
        try {
            return reply.get(10, TimeUnit.SECONDS);
        } finally {
            c.close();
        }
    }

    @Test
    @DisplayName("prefer：用戶端走 TLS，雙方確認彼此的 EK，訊息在確認後才送出")
    void tlsEndToEnd() throws Exception {
        AtomicReference<String> serverSaw = new AtomicReference<>();
        AtomicReference<String> clientSaw = new AtomicReference<>();
        Channel server = startServer(ChannelTls.Mode.PREFER, serverSaw);
        try {
            assertThat(call(ChannelTls.Mode.PREFER, server, clientSaw)).isEqualTo("echo:hello");
            assertThat(serverSaw.get()).isEqualTo(EK);
            assertThat(clientSaw.get()).isEqualTo(EK);
        } finally {
            server.close().sync();
        }
    }

    @Test
    @DisplayName("accept：伺服器同時收明文用戶端（舊版節點）")
    void acceptKeepsPlainClients() throws Exception {
        AtomicReference<String> serverSaw = new AtomicReference<>();
        AtomicReference<String> clientSaw = new AtomicReference<>();
        Channel server = startServer(ChannelTls.Mode.ACCEPT, serverSaw);
        try {
            assertThat(call(ChannelTls.Mode.ACCEPT, server, clientSaw)).isEqualTo("echo:hello");
            assertThat(serverSaw.get()).isNull(); // 明文連線沒有 TLS 身分
        } finally {
            server.close().sync();
        }
    }

    @Test
    @DisplayName("enforce：伺服器拒絕明文用戶端")
    void enforceRejectsPlainClients() throws Exception {
        AtomicReference<String> serverSaw = new AtomicReference<>();
        AtomicReference<String> clientSaw = new AtomicReference<>();
        Channel server = startServer(ChannelTls.Mode.ENFORCE, serverSaw);
        try {
            assertThat(call(ChannelTls.Mode.ACCEPT, server, clientSaw)).isNull(); // 連線被關閉，沒有回覆
        } finally {
            server.close().sync();
        }
    }

    @Test
    @DisplayName("enforce：對方 EK 未登記 → 身分確認失敗、斷線，訊息不會送出")
    void enforceRejectsUnregisteredPeer() throws Exception {
        AtomicReference<String> serverSaw = new AtomicReference<>();
        AtomicReference<String> clientSaw = new AtomicReference<>();
        Channel server = startServer(ChannelTls.Mode.ENFORCE, serverSaw);
        ChannelTls.keyLookup = ek -> Optional.empty();
        try {
            assertThat(call(ChannelTls.Mode.ENFORCE, server, clientSaw)).isNull();
            assertThat(serverSaw.get()).isNull(); // 伺服器沒有收到 "hello"
        } finally {
            server.close().sync();
        }
    }

    @Test
    @DisplayName("prefer：對方 EK 未登記 → 只寫 log，連線照常（換版期間不斷線）")
    void preferOnlyLogsFailures() throws Exception {
        AtomicReference<String> serverSaw = new AtomicReference<>();
        AtomicReference<String> clientSaw = new AtomicReference<>();
        Channel server = startServer(ChannelTls.Mode.PREFER, serverSaw);
        ChannelTls.keyLookup = ek -> Optional.empty();
        try {
            assertThat(call(ChannelTls.Mode.PREFER, server, clientSaw)).isEqualTo("echo:hello");
            assertThat(serverSaw.get()).isNull(); // 沒有確認到身分
        } finally {
            server.close().sync();
        }
    }

    @Test
    @DisplayName("反向通道 port 指定了別的 EK（enforce）→ 用戶端斷線，訊息不會送出")
    void enforceRejectsUnexpectedPeer() throws Exception {
        AtomicReference<String> serverSaw = new AtomicReference<>();
        AtomicReference<String> clientSaw = new AtomicReference<>();
        Channel server = startServer(ChannelTls.Mode.ENFORCE, serverSaw);
        PeerPins.pinReversePort(((InetSocketAddress) server.localAddress()).getPort(), "B".repeat(64));
        try {
            assertThat(call(ChannelTls.Mode.ENFORCE, server, clientSaw)).isNull();
            assertThat(serverSaw.get()).isNull(); // 伺服器沒有收到 "hello"
        } finally {
            server.close().sync();
        }
    }

    @Test
    @DisplayName("反向通道 port 指定的 EK 相符 → 照常連線")
    void expectedPeerIsAccepted() throws Exception {
        AtomicReference<String> serverSaw = new AtomicReference<>();
        AtomicReference<String> clientSaw = new AtomicReference<>();
        Channel server = startServer(ChannelTls.Mode.ENFORCE, serverSaw);
        PeerPins.pinReversePort(((InetSocketAddress) server.localAddress()).getPort(), EK.toLowerCase());
        try {
            assertThat(call(ChannelTls.Mode.ENFORCE, server, clientSaw)).isEqualTo("echo:hello");
            assertThat(clientSaw.get()).isEqualTo(EK);
        } finally {
            server.close().sync();
        }
    }

    @Test
    @DisplayName("指定 EK 比對：完整相同或至少 16 字的前段，不分大小寫")
    void pinMatching() {
        String ek = "621EB343" + "0".repeat(56);
        assertThat(PeerPins.matches(ek, ek)).isTrue();
        assertThat(PeerPins.matches("621eb34300000000", ek)).isTrue();
        assertThat(PeerPins.matches("621EB343", ek)).isFalse(); // 太短
        assertThat(PeerPins.matches("7C55477C00000000", ek)).isFalse();
        assertThat(PeerPins.matches(ek, null)).isFalse();
    }

    @Test
    @DisplayName("沒有 TPM：聲明不帶簽章")
    void noTpmMeansUnsignedProof() throws Exception {
        ChannelTls.tpm = () -> null;
        ChannelTls.Identity id = ChannelTls.create();
        assertThat(id.proof().getSignature()).isNull();
    }
}
