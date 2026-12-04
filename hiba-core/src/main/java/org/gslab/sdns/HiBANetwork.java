package org.gslab.sdns;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandler.Sharable;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileWriter;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;
import org.gslab.App;
import org.gslab.SdnNetwork;
import org.gslab.authorization.AuthorizationService;
import org.gslab.security.ChannelTls;
import org.gslab.security.FileTransferAuth;
import org.gslab.security.NodeIdentityBinding;
import org.gslab.security.PeerPins;
import org.gslab.util.AESUtil;
import org.gslab.util.CPUUsageRate;
import org.gslab.util.JsonFileUtil;
import org.gslab.util.ResourceCleanupManager;
import org.gslab.util.ReverseSSHTunnelManager;
import org.gslab.configuration.HibaNetworkConfig;
import org.gslab.configuration.MessageVerificationConfig;
import org.gslab.configuration.MobileNetworkConfig;
import org.gslab.configuration.SystemConfigurationLoader;
import org.gslab.configuration.TPMDeviceRegistryConfig;
import org.gslab.handlers.MessageTPMSignHandler;
import org.gslab.handlers.MessageTPMVerifyHandler;
import org.gslab.handlers.NonceValidator;
import org.gslab.message_hiba.AccountingTestMessage;
import org.gslab.message_hiba.AccountingTestResponse;
import org.gslab.message_hiba.BrokerStepDownNotice;
import org.gslab.message_hiba.FileTransferFormat;
import org.gslab.message_hiba.GetBrokerList;
import org.gslab.message_hiba.GetBrokerListResponse;
import org.gslab.message_hiba.GetBrokerNameMessage;
import org.gslab.message_hiba.GetBrokerNameResponse;
import org.gslab.message_hiba.LoginMessage;
import org.gslab.message_hiba.Message;
import org.gslab.message_hiba.NodeStatusReport;
import org.gslab.message_hiba.ResourceUpdateMessage;
import org.gslab.message_hiba.ScorePublishMessage;
import org.gslab.message_hiba.ScorePublishResponse;
import org.gslab.message_hiba.SyncMessage;
import org.gslab.message_hiba.TestMessage;
import org.gslab.message_hiba.TestResponse;
import org.gslab.message_hiba.TierCheckMessage;
import org.gslab.message_hiba.TierCheckResponse;
import org.gslab.message_hiba.connectionTestMessenge;
import org.gslab.message_hiba.connectionTestResponse;
import org.gslab.message_hiba.createReverseChannelMessage;
import org.gslab.message_hiba.createReverseChannelResponse;
import org.gslab.message_hiba.lowerBrokerScansMessage;
import org.gslab.message_hiba.lowerBrokerScansResponse;
import org.gslab.protocol.HiBAFrameDecoder;
import org.gslab.protocol.MessageCodec;
import org.gslab.sdnMobileControl.MobileNetworkController;
import org.gslab.sdnMobileControl.multicast.MobileMulticastReceiver;
import org.gslab.mService.multicast.MulticastController;
import org.gslab.mService.multicast.MulticastReceiver;
import org.gslab.mService.multicast.Traceroute;
import org.gslab.tpm.LastKnownKeyStore;
import org.gslab.tpm.PublicKeyCacheService;
import org.gslab.tpm.blockchain.Web3BlockchainService;
import org.gslab.mService.NTPServer;
import org.gslab.status.NodeStatusRegistry;
import org.gslab.tpm.exception.TPMConnectionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class HiBANetwork implements SdnNetwork {

    private static final Logger logger = LoggerFactory.getLogger(HiBANetwork.class);
    private final ReverseSSHTunnelManager sshTunnelManager = new ReverseSSHTunnelManager();

    public static int HIBA_PORT;

    private static final NioEventLoopGroup clientWorker = new NioEventLoopGroup();
    private static final NioEventLoopGroup sendMessageWorker = new NioEventLoopGroup();
    private String localServerHost = "";
    private String localName = "";

    private volatile String accountingServerHost = ""; // 目前連線的 accounting server（見 AcctRole，會隨代理的 broker 改變）

    private static final long SEND_MESSAGE_TIMEOUT_SECONDS = 10; // sendMessage() max wait for a reply

    private volatile Channel brokerChannel; // lower layer connection to upper layer broker channel.
    private volatile Channel accountingServerChannel; // Accounting server heartBeat channel.（AcctRole 從其他執行緒讀）

    private final Map<Channel, Map.Entry<String, String>> clients = new ConcurrentHashMap<>(); // Broker manages the
    // lower
    // layer nodes list.
    private final Map<Channel, Map.Entry<String, String>> acctLowerBroker = new ConcurrentHashMap<>(); // Accounting
    // server
    // heartbeat broker
    // list.
    private final ArrayList<String> brokerList = new ArrayList<>(); // Accounting server returns all broker lists used
    // broker 位址 → 它登入 acct 連線時驗證過的 EK（C2，和 brokerList 一起回給下層 broker）；兩者都用 brokerList 當鎖
    private final Map<String, String> brokerEks = new HashMap<>();
    // by
    // lower brokers.

    private Initializer cInitializer = null; // client initializer => sdnNetwork(interface) 用
    private Initializer sInitializer = null; // server initializer

    private final AtomicBoolean isServer = new AtomicBoolean(false); // if node = accounting server, this value = true.
    private static Bootstrap clientBootstrap = null;

    private BrokerKeepAliver brokerKeepAliver = null;
    private ClientKeepAliver clientKeepAliver = null;
    private AcctServerKeepAliver acctServerKeepAliver = null;
    private AcctClientKeepAliver acctClientKeepAliver = null;

    // Multicast
    private MulticastBrokerSelector multicastBrokerSelector = null;
    public static final Map<String, Object> mulitcastMap = new HashMap<>();
    public static final Map<String, Object> brokerInformation = new HashMap<>();
    /**
     * 連不上的 broker：nodeName → 列入時間（毫秒）。
     * 列入後 {@link #BLACKLIST_TTL_MS} 自動失效，不論本機是什麼模式；
     * 原本只在選舉中（init）才會清除，本機當上 broker 後就永遠不清，
     * 導致它一直忽略另一個 broker 的廣播、不讓位，同網段長期存在兩個 broker。
     */
    public static final Map<String, Long> blackList = new ConcurrentHashMap<>();

    public static final long BLACKLIST_TTL_MS = 60_000;

    /** 這個 broker 是否在黑名單中（過期的記錄順便移除） */
    public static boolean isBlacklisted(String nodeName) {
        if (nodeName == null) {
            return false;
        }
        Long addedAt = blackList.get(nodeName);
        if (addedAt == null) {
            return false;
        }
        if (System.currentTimeMillis() - addedAt >= BLACKLIST_TTL_MS) {
            blackList.remove(nodeName, addedAt);
            return false;
        }
        return true;
    }
    public static String MULTICAST_INTERFACE;
    public static String LOCAL_IP;
    public static String BROKER_IP;
    // 本機的 broker 選舉分數（device/score.json），放進 broker 信標讓同網段的其他 broker 比較
    public static volatile float localScore = 0;
    // 同網段有另一個 broker 勝出時，由 MulticastReceiver 設定；由 MulticastBrokerSelector 執行讓位
    private static final AtomicReference<Map.Entry<String, String>> stepDownTarget = new AtomicReference<>();

    public static void requestStepDown(String winnerName, String winnerIP) {
        stepDownTarget.set(Map.entry(winnerName, winnerIP));
    }

    // 節點狀態報告用：broker 每 NODE_REPORT_INTERVAL_SEC 秒向 accounting server 報告自己與下層節點
    private static final int NODE_REPORT_INTERVAL_SEC = 5;
    private static final int RESOURCE_SUMMARY_MAX_KEYS = 12;
    private static final int RESOURCE_SUMMARY_MAX_CHARS = 120;
    private volatile Supplier<Map<String, Object>> localResourceSource = Map::of;
    private volatile Function<String, Map<String, Object>> nodeResourceSource = name -> null;
    private volatile String localEkFingerprint = null;

    final SimpleDateFormat dateFormat = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS");

    public static final Map<String, Object> reverseChannelList = new ConcurrentHashMap<>(); // Netty 與分派執行緒都會存取
    public static final ArrayList<String> usingPort = new ArrayList<>();

    /** 這條連線對方的 EK：TLS 身分確認過的優先，其次是訊息 TPM 簽章驗證過的；都沒有時為 null */
    static String peerEk(Channel channel) {
        if (channel == null) {
            return null;
        }
        String ek = channel.attr(ChannelTls.TLS_PEER_EK).get();
        if (ek == null || ek.isBlank()) {
            ek = channel.attr(MessageTPMVerifyHandler.PEER_EK_FINGERPRINT).get();
        }
        return ek == null || ek.isBlank() ? null : ek;
    }

    /** 本機 EK（沒有 TPM 或讀取失敗時為 null） */
    static String selfEk() {
        try {
            return HiBAInitial.tpmService == null ? null : HiBAInitial.tpmService.getEKFingerprint();
        } catch (Exception e) {
            return null;
        }
    }

    /** usingPort 由多個執行緒修改：一律在 synchronized (usingPort) 內存取；送給上層時用複本 */
    static ArrayList<String> usingPortSnapshot() {
        synchronized (usingPort) {
            return new ArrayList<>(usingPort);
        }
    }

    static void addUsingPort(int port) {
        synchronized (usingPort) {
            String p = String.valueOf(port);
            if (!usingPort.contains(p)) {
                usingPort.add(p);
            }
        }
    }
    /** 下層 broker 的 EK → 上次分配給它的反向通道 port（重連時沿用，C2a） */
    private static final Map<String, Integer> reversePortByEk = new java.util.concurrent.ConcurrentHashMap<>();

    private final Web3BlockchainService tpmDeviceRegistryService;

    HibaNetworkConfig hibaNetworkConfig;
    MobileNetworkConfig mobileNetworkConfig;

    public HiBANetwork(HibaNetworkConfig hibaNetworkConfig, MobileNetworkConfig mobileNetworkConfig)
            throws TPMConnectionException {
        this.hibaNetworkConfig = hibaNetworkConfig;
        this.mobileNetworkConfig = mobileNetworkConfig;

        localName = this.hibaNetworkConfig.getNodeName();
        accountingServerHost = this.hibaNetworkConfig.getAccountingServerIP();

        this.multicastBrokerSelector = this.new MulticastBrokerSelector();
        this.brokerKeepAliver = this.new BrokerKeepAliver();
        this.clientKeepAliver = this.new ClientKeepAliver();
        this.acctClientKeepAliver = this.new AcctClientKeepAliver();
        this.acctServerKeepAliver = this.new AcctServerKeepAliver();
        // 找目前的 accounting server 時先問上層 broker（見 AcctRole）
        AcctRole.setUpperBrokerSupplier(() -> {
            Channel upper = brokerChannel;
            return upper != null && upper.isActive() && upper.remoteAddress() instanceof InetSocketAddress a
                    ? a.getAddress().getHostAddress()
                    : null;
        });
        // acct 連線還連著：連著的那台就是目前的 accounting server（它不再擔任時會關掉所有 acct 連線）
        AcctRole.setConnectedAcctSupplier(() -> {
            Channel acct = accountingServerChannel;
            return acct != null && acct.isActive() ? accountingServerHost : null;
        });

        TPMDeviceRegistryConfig tpmDeviceRegistryConfig =
                new SystemConfigurationLoader("./env.json").loadTPMDeviceRegistryConfig();

        this.tpmDeviceRegistryService = new Web3BlockchainService.Builder()
                .rpcUrl(tpmDeviceRegistryConfig.getRpcUrl())
                .contractAddress(tpmDeviceRegistryConfig.getContractAddress())
                .privateKey(tpmDeviceRegistryConfig.getPrivateKey())
                .cacheService(new PublicKeyCacheService(Path.of(LastKnownKeyStore.DEFAULT_FILE)))
                .build();
        tpmDeviceRegistryService.warnIfAdminKeyAsync();
        // M1 多 Validator 授權（env.json Authorization.mode≠off 時才會啟用）
        AuthorizationService.init(tpmDeviceRegistryService);
        // 檔案傳輸（8088）的傳送端簽章驗證用鏈上公鑰
        FileTransferAuth.init(tpmDeviceRegistryService);
        // 節點之間連線的 TLS 與 TPM 身分綁定（C1）
        ChannelTls.init(tpmDeviceRegistryService);

        clientBootstrap = new Bootstrap()
                .group(clientWorker)
                .channel(NioSocketChannel.class)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 1000)
                .handler(
                        new ChannelInitializer<>() { // 創建一個通道的初始化對象
                            @Override
                            protected void initChannel(Channel channel) {
                                addProtocolHandlers(channel, false); // TLS、解碼、TLS 身分確認、TPM 驗證與簽章

                                channel.pipeline().addLast(new ChannelInboundHandlerAdapter() {
                                    @Override
                                    public void channelActive(ChannelHandlerContext ctx)
                                            throws Exception { // 通道就緒時執行 =>
                                        // 連線至TopNetwork後,
                                        // 執行以下
                                        localServerHost = LOCAL_IP;
                                        // 不能在這裡 await：用了 TLS 時，訊息要等對方身分確認後才送出，
                                        // 在 event loop 上等待會丟出 BlockingOperationException（送出順序不變）
                                        ctx.channel().writeAndFlush(new GetBrokerNameMessage()); // 詢問broker名子
                                        ctx.channel()
                                                .writeAndFlush(new LoginMessage(
                                                        localName, localServerHost, HIBA_PORT)); // 登入broker
                                        ctx.channel().writeAndFlush(new FileTransferFormat());
                                        super.channelActive(ctx);
                                    }
                                });

                                channel.pipeline().addLast(new SimpleChannelInboundHandler<GetBrokerNameResponse>() {
                                    @Override
                                    protected void channelRead0(ChannelHandlerContext ctx, GetBrokerNameResponse msg) {
                                        brokerKeepAliver.setBrokerName(msg.getName());
                                    }
                                });

                                channel.pipeline().addLast(brokerKeepAliver);
                                channel.pipeline().addLast(acctServerKeepAliver);

                                channel.pipeline().addLast(new ChannelDuplexHandler() {
                                    @Override
                                    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {}
                                });

                                if (cInitializer != null) {
                                    cInitializer.initial(channel);
                                }
                            }
                        });

        isServer.set(false);
    }

    public static Bootstrap useClientBootstrap() {
        return clientBootstrap;
    }

    public HiBANetwork() throws TPMConnectionException {
        localName = "server";
        this.acctClientKeepAliver = this.new AcctClientKeepAliver();
        isServer.set(true);

        TPMDeviceRegistryConfig tpmDeviceRegistryConfig =
                new SystemConfigurationLoader("./env.json").loadTPMDeviceRegistryConfig();

        this.tpmDeviceRegistryService = new Web3BlockchainService.Builder()
                .rpcUrl(tpmDeviceRegistryConfig.getRpcUrl())
                .contractAddress(tpmDeviceRegistryConfig.getContractAddress())
                .privateKey(tpmDeviceRegistryConfig.getPrivateKey())
                .cacheService(new PublicKeyCacheService(Path.of(LastKnownKeyStore.DEFAULT_FILE)))
                .build();
        tpmDeviceRegistryService.warnIfAdminKeyAsync();
        FileTransferAuth.init(tpmDeviceRegistryService);
        // 節點之間連線的 TLS 與 TPM 身分綁定（C1）
        ChannelTls.init(tpmDeviceRegistryService);

        // 節點狀態頁（/nodes、/api/nodes）只在 accounting server 上啟用
        NodeStatusRegistry.get().enable(HiBAInitial.nodeName, tpmDeviceRegistryService);
    }

    /**
     * 由 App 提供資源資料，broker 送狀態報告時附上每台節點的資源摘要。
     *
     * @param local 本機的資源
     * @param byNode nodeName → 該下層節點回報的資源（沒有則回傳 null）
     */
    public void setResourceSources(Supplier<Map<String, Object>> local, Function<String, Map<String, Object>> byNode) {
        this.localResourceSource = local;
        this.nodeResourceSource = byNode;
    }

    public void start() throws Exception {

        HIBA_PORT = HiBAInitial.HIBA_PORT;
        setChannelPubKey("clear");

        startServer(new InetSocketAddress("0.0.0.0", HIBA_PORT), false); // main Reactor
        if (isServer.get()) {
            // 各 broker 的 acct 連線改用獨立的 port（見 AcctRole），舊的 HIBA_PORT 也照常接受
            startServer(new InetSocketAddress("0.0.0.0", AcctRole.acctPort()), true);
            new Thread(acctClientKeepAliver).start(); // accounting server receives and management the lower layer
            // broker check.
            // 專用的 accounting server 沒有上層可以報告：自己每 5 秒記一次，節點狀態頁的根卡片才有 EK、鏈上註冊與錢包
            Thread selfReporter = new Thread(this::reportSelfLoop, "acct-self-report");
            selfReporter.setDaemon(true);
            selfReporter.start();
        } else {
            if (HiBAInitial.MobileControllerState || !HiBAInitial.hibaNetworkInterfaceInfo.isEmpty()) {
                if (HiBAInitial.MobileControllerState) {
                    File jsonList = new File("./RSU.json");
                    Map<String, Object> RSUWiFiList = new HashMap<>();
                    RSUWiFiList = JsonFileUtil.ReadFile(jsonList).toMap();
                    new Thread(new MobileNetworkController(RSUWiFiList)).start();
                    if (HiBAInitial.startOBU) {
                        new Thread(new MobileMulticastReceiver()).start();
                    }
                    MULTICAST_INTERFACE = HiBAInitial.wifiInterface;
                    LOCAL_IP = "None";
                } else {
                    MULTICAST_INTERFACE = HiBAInitial.hibaNetworkInterfaceInfo.get("interface");
                    LOCAL_IP = HiBAInitial.hibaNetworkInterfaceInfo.get("address");
                }
                logger.atInfo()
                        .addKeyValue("multicastInterface", MULTICAST_INTERFACE)
                        .log("MULTICAST_INTERFACE: {}", MULTICAST_INTERFACE);
                new Thread(new MulticastController()).start(); // Multicast controller. Multicast main controller.
                new Thread(new MulticastReceiver()).start(); // Multicast receiver.
                new Thread(multicastBrokerSelector).start(); // Multicast broker selector.
                new Thread(brokerKeepAliver).start(); // lower layer to upper layer broker KeepAlive.
                Thread.sleep(500);
                new Thread(clientKeepAliver).start(); // The broker receives and management the lower layer node check.
                Thread.sleep(300);
                new Thread(acctServerKeepAliver).start(); // The broker to accounting server KeepAlive.
                new Thread(new HiBAFileTransferServer()).start(); // HiBA data plane file transfer server.
                // 根網段的 broker 擔任 accounting server（見 AcctRole）
                new Thread(acctClientKeepAliver, "acct-lower-broker").start();
                new Thread(new AcctRoleManager(), "acct-role").start();
            } else {
                logger.atError().log("Can't connect to Accounting server.");
                logger.atError().log("Exiting due to inability to connect to Accounting server.");
                System.exit(0);
            }
        }
    }

    private void delay(int time) {
        try {
            TimeUnit.SECONDS.sleep(time);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * HiBA 協定（8091、8093）pipeline 的前段，伺服器與用戶端共用：
     * TLS（依 TransferSecurity.channelTls）→ 解碼 → TLS 身分確認 → TPM 驗證 → TPM 簽章。
     * 以前同樣的內容複製在 4 個地方。
     */
    private void addProtocolHandlers(Channel channel, boolean server) {
        ChannelPipeline p = channel.pipeline();
        p.addLast(new HiBAFrameDecoder());
        p.addLast(new MessageCodec());
        ChannelTls.installIdentityCheck(p);
        // TPM 驗證 Handler（驗證接收到的 SignedMessage）
        p.addLast(
                "tpmVerify",
                new MessageTPMVerifyHandler(
                        HiBAInitial.tpmVerificationMode,
                        tpmDeviceRegistryService,
                        MessageVerificationConfig.defaultConfig(),
                        NonceValidator.getInstance(),
                        HiBAInitial.tpmSignatureVerification,
                        HiBAInitial.rejectUnsignedMessages));
        // TPM 簽章 Handler（將 Message 包裝成 SignedMessage）
        p.addLast("tpmSign", new MessageTPMSignHandler(HiBAInitial.tpmService, HiBAInitial.tpmSignatureVerification));
        if (server) {
            ChannelTls.installServer(p);
        } else {
            ChannelTls.installClient(p);
        }
    }

    /**
     * @param acctPipeline true：accounting server 的連線（下層 broker 的 acct 連線、狀態報告、讓位通知）；
     *     專用的 accounting server 上兩個 port 都是 true
     * @return 關閉這個 server 用
     */
    public ServerHandle startServer(InetSocketAddress address, boolean acctPipeline) { // MainReactor
        final boolean acct = acctPipeline || isServer.get();
        NioEventLoopGroup computeBossWorker = new NioEventLoopGroup();
        ChannelFuture bindFuture = new ServerBootstrap()
                .group(computeBossWorker)
                .channel(NioServerSocketChannel.class)
                .childHandler(new ChannelInitializer<NioSocketChannel>() {
                    @Override
                    protected void initChannel(NioSocketChannel channel) { // Netty服務初始化
                        // 新增編解碼
                        addProtocolHandlers(channel, true); // TLS、解碼、TLS 身分確認、TPM 驗證與簽章
                        channel.pipeline()
                                .addLast(
                                        new SimpleChannelInboundHandler<LoginMessage>() { // 處理連線進來的Node
                                            @Override
                                            protected void channelRead0(
                                                    ChannelHandlerContext ctx, LoginMessage msg) { // 新節點加入,
                                                // 傳送其他節點資訊給他,
                                                // 讓他判斷是否同層
                                                // 名稱必須屬於簽這則訊息的 EK（C2a）
                                                if (!acct
                                                        && !NodeIdentityBinding.get()
                                                                .admit(
                                                                        msg.getName(),
                                                                        ctx.channel()
                                                                                .attr(MessageTPMVerifyHandler
                                                                                        .PEER_EK_FINGERPRINT)
                                                                                .get(),
                                                                        "login",
                                                                        ctx.channel().remoteAddress())) {
                                                    ctx.close();
                                                    return;
                                                }
                                                logger.atInfo()
                                                        .addKeyValue("nodeName", msg.getName())
                                                        .log("{} join group.", msg.getName());
                                                if (acct) {
                                                    acctLowerBroker.put(
                                                            channel, Map.entry(msg.getName(), msg.getServerIp()));
                                                } else {
                                                    clients.put(channel, Map.entry(msg.getName(), msg.getServerIp()));
                                                    logger.atDebug().log("Current Clients: {}", clients);
                                                }
                                            }
                                        });

                        channel.pipeline().addLast(new SimpleChannelInboundHandler<connectionTestMessenge>() {
                            @Override
                            protected void channelRead0(ChannelHandlerContext ctx, connectionTestMessenge msg) {
                                ctx.channel().writeAndFlush(new connectionTestResponse());
                            }
                        });

                        channel.pipeline().addLast(new SimpleChannelInboundHandler<lowerBrokerScansMessage>() {
                            @Override
                            protected void channelRead0(ChannelHandlerContext ctx, lowerBrokerScansMessage msg) {
                                String responseMessage = "";
                                logger.atInfo()
                                        .addKeyValue("multicastMode", MulticastController.getMode())
                                        .addKeyValue("brokerIP", BROKER_IP)
                                        .log("{}  BROKER_IP: {}", MulticastController.getMode(), BROKER_IP);

                                if (MulticastController.getMode().equals("isBroker")) {
                                    logger.atInfo()
                                            .addKeyValue("localIP", LOCAL_IP)
                                            .log(
                                                    "Received lower tier Broker scanning message, reply my address: {}",
                                                    LOCAL_IP);
                                    responseMessage = LOCAL_IP;
                                } else if (MulticastController.getMode().equals("isClient")
                                        || MulticastController.getMode().equals("waiting")) {
                                    logger.atInfo()
                                            .addKeyValue("brokerIP", BROKER_IP)
                                            .log(
                                                    "Received lower tier Broker scanning message, reply to my Broker address: {}",
                                                    BROKER_IP);
                                    responseMessage = BROKER_IP;
                                } else {
                                    responseMessage = "None";
                                }
                                ctx.channel().writeAndFlush(new lowerBrokerScansResponse(responseMessage));
                            }
                        });

                        channel.pipeline().addLast(new SimpleChannelInboundHandler<GetBrokerNameMessage>() {
                            ////// 不太懂這邊為什麼回傳的broker是server自己??
                            @Override
                            protected void channelRead0(ChannelHandlerContext ctx, GetBrokerNameMessage msg) {
                                // acct 連線回 "server"（和專用 accounting server 相同），連線端才不會把它當成上層 broker 的名字
                                ctx.channel().writeAndFlush(new GetBrokerNameResponse(acct ? "server" : localName));
                            }
                        });

                        channel.pipeline().addLast(new SimpleChannelInboundHandler<GetBrokerList>() {
                            @Override
                            protected void channelRead0(ChannelHandlerContext ctx, GetBrokerList msg) {
                                ArrayList<String> list;
                                Map<String, String> eks;
                                synchronized (brokerList) { // 清單由 keep-alive 執行緒更新，複製一份再送
                                    list = new ArrayList<>(brokerList);
                                    eks = new HashMap<>(brokerEks);
                                }
                                ctx.channel().writeAndFlush(new GetBrokerListResponse(list, eks));
                            }
                        });

                        channel.pipeline().addLast(new SimpleChannelInboundHandler<createReverseChannelMessage>() {
                            @Override
                            protected void channelRead0(ChannelHandlerContext ctx, createReverseChannelMessage msg) {
                                String lowerNodeDeviceName = msg.getDeviceName();
                                String lowerLayerAddress = msg.getLowerLayerAddress();
                                String lowerLayerPubKey = msg.getPubKey();
                                String nodeName = msg.getLowerLayerNodeName();
                                String connectionTime = msg.getConnectionTime();
                                ArrayList<String> nodeUsedPort = msg.getLowerNodeUsedPort();
                                String plaintext = AESUtil.decryptAES(lowerLayerPubKey, connectionTime);
                                logger.atInfo()
                                        .addKeyValue("nodeName", nodeName)
                                        .log(
                                                "Receive the lower tier to create a reverse channel information, node: {}",
                                                nodeName);
                                // 名稱必須屬於簽這則訊息的 EK（C2a），否則別台可以把這個名稱的反向通道改指向自己
                                String senderEk = ctx.channel()
                                        .attr(MessageTPMVerifyHandler.PEER_EK_FINGERPRINT)
                                        .get();
                                if (!NodeIdentityBinding.get()
                                        .admit(nodeName, senderEk, "reverse channel request",
                                                ctx.channel().remoteAddress())) {
                                    ctx.close();
                                    return;
                                }
                                boolean setChannelState = setChannelPubKey(plaintext);
                                // 同一台設備重連時沿用上次的 port（它自己的舊 SSH 通道會在重建前被結束），
                                // 不再每次重連都佔用一個新的 port
                                Integer previousPort = senderEk == null ? null : reversePortByEk.get(senderEk);
                                if (setChannelState && previousPort != null) {
                                    Map<String, String> info = new HashMap<>();
                                    info.put("deviceName", lowerNodeDeviceName);
                                    info.put("port", String.valueOf(previousPort));
                                    info.put("ip", lowerLayerAddress);
                                    info.put("ek", senderEk);
                                    if (nodeName != null) {
                                        reverseChannelList.put(nodeName, info);
                                    }
                                    PeerPins.pinReversePort(previousPort, senderEk);
                                    logger.atInfo().log("The {} is using port {} (same as before)", nodeName, previousPort);
                                    String resConnectionTime = Long.toString(System.currentTimeMillis());
                                    ctx.channel()
                                            .writeAndFlush(new createReverseChannelResponse(
                                                    AESUtil.encryptAES(HiBAInitial.pubKey, resConnectionTime),
                                                    HiBAInitial.sysName,
                                                    LOCAL_IP,
                                                    previousPort,
                                                    resConnectionTime));
                                } else if (setChannelState) {
                                    int port = 0;
                                    // ArrayList<String> usingPort = new ArrayList<>();
                                    // for (String key : reverseChannelList.keySet()) {
                                    // Map<String, Object> ChannelInfo = (Map<String, Object>)
                                    // reverseChannelList.get(key);
                                    // usingPort.add((String) ChannelInfo.get("port"));
                                    // }
                                    // System.out.println("Local使用中的Port: " + usingPort + " / LowerNode使用中的Port" +
                                    // nodeUsedPort);
                                    synchronized (usingPort) { // 檢查與登記之間不能被別的請求插隊
                                    for (port = 9000; port <= 9399; port++) {
                                        // if (!reverseChannelList.containsValue(port)) {
                                        if (!usingPort.contains(String.valueOf(port))
                                                && !nodeUsedPort.contains(String.valueOf(port))) { //
                                            logger.atInfo()
                                                    .addKeyValue("reverseChannelList", reverseChannelList)
                                                    .log("Reverse channel list: {}", reverseChannelList);
                                            Map<String, String> info = new HashMap<>();
                                            info.put("deviceName", lowerNodeDeviceName);
                                            info.put("port", String.valueOf(port));
                                            info.put("ip", lowerLayerAddress);
                                            if (senderEk != null) {
                                                info.put("ek", senderEk);
                                                reversePortByEk.put(senderEk, port);
                                                // 之後經這個 port 送檔時，對方必須是這個 EK（C2b）
                                                PeerPins.pinReversePort(port, senderEk);
                                            }
                                            if (nodeName != null) {
                                                reverseChannelList.put(nodeName, info);
                                            }
                                            logger.atInfo()
                                                    .addKeyValue("nodeName", nodeName)
                                                    .addKeyValue("port", port)
                                                    .log("The {} is using port {}", nodeName, port);
                                            // 斷線時不釋放：舊的 SSH 通道可能還佔著這個 port。同一個 EK 重連會沿用同一個 port
                                            // （reversePortByEk），所以這份清單最多和下層設備數一樣多，不會一直增加
                                            addUsingPort(port);
                                            break;
                                        }
                                    }
                                    }
                                    String resConnectionTime = Long.toString(System.currentTimeMillis());
                                    String ciphertext = AESUtil.encryptAES(HiBAInitial.pubKey, resConnectionTime);
                                    ctx.channel()
                                            .writeAndFlush(new createReverseChannelResponse(
                                                    ciphertext,
                                                    HiBAInitial.sysName,
                                                    LOCAL_IP,
                                                    port,
                                                    resConnectionTime));
                                } else {
                                    logger.atInfo().log("Set channel PubKey error.");
                                }
                            }
                        });

                        channel.pipeline()
                                .addLast(
                                        new SimpleChannelInboundHandler<TierCheckMessage>() { // Tier check
                                            // response
                                            @Override
                                            protected void channelRead0(
                                                    ChannelHandlerContext ctx, TierCheckMessage msg) {
                                                logger.atInfo().log("Receive TierCheck Message");
                                                AtomicBoolean checkSuccess = new AtomicBoolean(true);
                                                if (!msg.isChecked()) {
                                                    String host = ((InetSocketAddress) ctx.channel()
                                                                    .remoteAddress())
                                                            .getAddress()
                                                            .getHostAddress();
                                                    try {
                                                        sendMessage(host, new TierCheckMessage(true));
                                                    } catch (Exception e) {
                                                        checkSuccess.set(false);
                                                    }
                                                }
                                                logger.atInfo().log("Send TierCheck Response");
                                                ctx.channel().writeAndFlush(new TierCheckResponse(checkSuccess.get()));
                                            }
                                        });
                        if (!acct) {
                            channel.pipeline()
                                    .addLast(multicastBrokerSelector); // channel.pipeline().addLast(brokerSelector);
                        }

                        if (acct) {
                            // 節點狀態頁：broker 的狀態報告與讓位通知
                            channel.pipeline().addLast(new SimpleChannelInboundHandler<NodeStatusReport>() {
                                @Override
                                protected void channelRead0(ChannelHandlerContext ctx, NodeStatusReport msg) {
                                    String remoteIp = ((InetSocketAddress) ctx.channel().remoteAddress())
                                            .getAddress()
                                            .getHostAddress();
                                    NodeStatusRegistry.get()
                                            .onReport(
                                                    msg,
                                                    ctx.channel()
                                                            .attr(MessageTPMVerifyHandler.PEER_EK_FINGERPRINT)
                                                            .get(),
                                                    remoteIp);
                                }
                            });
                            channel.pipeline().addLast(new SimpleChannelInboundHandler<BrokerStepDownNotice>() {
                                @Override
                                protected void channelRead0(ChannelHandlerContext ctx, BrokerStepDownNotice msg) {
                                    NodeStatusRegistry.get().onStepDown(msg);
                                }
                            });
                            channel.pipeline().addLast(acctClientKeepAliver);
                        } else {
                            channel.pipeline().addLast(clientKeepAliver);
                        }

                        // 一般節點代理 accounting server 的 acct port 只處理 acct 訊息，不接應用層的處理器
                        if (sInitializer != null && (isServer.get() || !acct)) {
                            sInitializer.initial(channel);
                        }

                        channel.pipeline().addLast(new ChannelInboundHandlerAdapter() {
                            @Override
                            public void channelInactive(ChannelHandlerContext ctx) throws Exception {
                                Channel clientChannel = ctx.channel();

                                if (acct) {
                                    if (acctLowerBroker.containsKey(clientChannel)) {
                                        String nodeName = acctLowerBroker
                                                .get(clientChannel)
                                                .getKey();
                                        logger.atInfo().log("{} Leave Group.", nodeName);
                                        acctClientKeepAliver.counter.remove(clientChannel);
                                        acctLowerBroker.remove(clientChannel);
                                    }
                                } else {
                                    if (clients.containsKey(clientChannel)) {
                                        String nodeName =
                                                clients.get(clientChannel).getKey();
                                        logger.atInfo()
                                                .addKeyValue("nodeName", nodeName)
                                                .log("{} Leave Group.", nodeName);
                                        // LOGGER.info("now All Resource : " + App.getResource());
                                        clientKeepAliver.counter.remove(clientChannel);
                                        clients.remove(clientChannel);
                                        // 同名的新連線已經登入（重連時舊連線較晚關閉）：不要刪掉它剛登記的反向通道
                                        boolean reconnected = clients.values().stream()
                                                .anyMatch(e -> nodeName.equals(e.getKey()));
                                        if (!reconnected) {
                                            reverseChannelList.remove(nodeName);
                                            if (!isServer.get()) {
                                                multicastBrokerSelector.sameTierNodes.remove(nodeName);
                                            }
                                        }
                                        if (clients.isEmpty() && !isServer.get()) {
                                            logger.atInfo().log("Local is not Broker now.");
                                            // multicastBrokerSelector.setLocalBroker(false);
                                            multicastBrokerSelector.sameTierNodes.clear();
                                            MulticastController.startMulticastTime = 0;
                                            MulticastController.setMode("init");
                                        }
                                        logger.atInfo()
                                                .addKeyValue("clients", clients)
                                                .log("Alive Clients : {}", clients);
                                    }
                                }

                                super.channelInactive(ctx);
                            }
                        });

                        channel.pipeline().addLast(new ChannelDuplexHandler() {
                            @Override
                            public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {}
                        });
                    }
                })
                .bind(address);
        return new ServerHandle(bindFuture, computeBossWorker);
    }

    /** {@link #startServer} 啟動的 server；代理 accounting server 結束時用來關掉 acct port */
    public record ServerHandle(ChannelFuture bindFuture, NioEventLoopGroup group) {
        /** 等待 bind 完成；port 被占用等失敗時回傳 false 並釋放資源 */
        boolean awaitBound() throws InterruptedException {
            bindFuture.await();
            if (!bindFuture.isSuccess()) {
                group.shutdownGracefully();
                return false;
            }
            return true;
        }

        void close() {
            bindFuture.channel().close();
            group.shutdownGracefully(); // 也會關閉這個 server 上所有已接受的連線
        }
    }

    public ChannelFuture connectToBroker(Bootstrap bootstrap, String brokerHost) throws InterruptedException {
        return connectTo(bootstrap, brokerHost, HIBA_PORT);
    }

    public ChannelFuture connectTo(Bootstrap bootstrap, String host, int port) throws InterruptedException {
        // 跨網路：私有位址改連對應的位址，並用較長的連線逾時（見 CrossSite）
        CrossSite cs = CrossSite.get();
        String target = cs.resolve(host);
        Bootstrap b = cs.isWan(target)
                ? bootstrap.clone().option(ChannelOption.CONNECT_TIMEOUT_MILLIS, cs.connectTimeoutMs(target))
                : bootstrap;
        ChannelFuture connectFuture = b.connect(new InetSocketAddress(target, port));
        connectFuture.await();
        return connectFuture;
    }

    public Object sendMessage(String host, Message message) throws Exception {
        AtomicReference<Object> response = new AtomicReference<>();
        String target = CrossSite.get().resolve(host);
        ChannelFuture channelFuture = new Bootstrap()
                .group(sendMessageWorker)
                .channel(NioSocketChannel.class)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, CrossSite.get().connectTimeoutMs(target))
                .handler(new ChannelInitializer<>() {
                    @Override
                    protected void initChannel(Channel channel) {
                        addProtocolHandlers(channel, false); // TLS、解碼、TLS 身分確認、TPM 驗證與簽章
                        channel.pipeline().addLast(new ChannelInboundHandlerAdapter() {

                            @Override
                            public void channelActive(ChannelHandlerContext ctx) throws Exception {
                                ctx.channel().writeAndFlush(message);
                                super.channelActive(ctx);
                            }

                            @Override
                            public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
                                response.set(msg);
                                // Close only after a complete message has been decoded. Closing in
                                // channelReadComplete drops the rest of a message split across TCP
                                // segments that arrive a few ms apart (e.g. over Wi-Fi).
                                ctx.channel().close();
                                super.channelRead(ctx, msg);
                            }
                        });
                    }
                })
                .connect(new InetSocketAddress(target, HIBA_PORT));

        channelFuture.await();

        if (!channelFuture.isSuccess()) {
            throw new Exception(channelFuture.cause());
        }

        // Bounded wait: the peer may never answer now that we no longer close after the first read
        if (!channelFuture.channel().closeFuture().await(SEND_MESSAGE_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            channelFuture.channel().close();
        }

        return response.get();
    }

    @Override
    public Map<Channel, Entry<String, String>> getClients() {
        return clients;
    }

    @Override
    public Entry<String, String> getLocal() {
        return Map.entry(localName, localServerHost);
    }

    @Override
    public Channel getBrokerChannel() {
        return brokerChannel;
    }

    @Override
    public void clientInitialHandler(Initializer initializer) {
        this.cInitializer = initializer;
    }

    @Override
    public void serverInitialHandler(Initializer initializer) {
        this.sInitializer = initializer;
    }

    public boolean setChannelPubKey(String pubKey) {
        try {
            if ("clear".equals(pubKey)) {
                FileWriter authFile = new FileWriter("./auth_ch");
                authFile.write("");
                authFile.flush();
                authFile.close();
            } else {
                FileWriter authFile = new FileWriter("./auth_ch", true);
                // 下層 broker 的金鑰只能用來建立反向通道（-R 轉發 port），不能登入 shell 或做其他轉發
                String key = pubKey.trim();
                boolean hasOptions = !(key.startsWith("ssh-") || key.startsWith("ecdsa-") || key.startsWith("sk-"));
                authFile.write((hasOptions ? key : "restrict,port-forwarding " + key) + "\n");
                authFile.flush();
                authFile.close();
            }
            // sshd 的 StrictModes：授權金鑰檔不能讓其他人寫入，否則整個檔案會被忽略
            try {
                java.nio.file.Files.setPosixFilePermissions(
                        java.nio.file.Path.of("./auth_ch"),
                        java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
            } catch (UnsupportedOperationException | java.io.IOException ignored) {
                // Windows 等不支援 POSIX 權限的系統
            }
            return true;
        } catch (Exception e) {
            e.printStackTrace();
            return false;
        }
    }

    @Override
    public void sendShortConnectMessage(String hostName, Message message, Initializer initializer) throws Exception {
        sendConnectMessage(hostName, message, initializer, true); // 預設為短連線
    } // 新增支援長連線的方法

    @Override
    public void sendConnectMessage(String hostName, Message message, Initializer initializer, boolean closeAfterSend)
            throws Exception {
        NioEventLoopGroup bossWorker = new NioEventLoopGroup();
        String target = CrossSite.get().resolve(hostName);
        ChannelFuture channelFuture = new Bootstrap()
                .group(bossWorker)
                .channel(NioSocketChannel.class)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, CrossSite.get().connectTimeoutMs(target))
                .handler(new ChannelInitializer<>() {
                    @Override
                    protected void initChannel(Channel channel) {
                        addProtocolHandlers(channel, false); // TLS、解碼、TLS 身分確認、TPM 驗證與簽章
                        if (initializer != null) {
                            initializer.initial(channel);
                        }

                        channel.pipeline().addLast(new ChannelInboundHandlerAdapter() {

                            @Override
                            public void channelActive(ChannelHandlerContext ctx) throws Exception {
                                // 在連線建立且所有 handlers 設置完成後才發送訊息
                                ctx.channel().writeAndFlush(message);
                                super.channelActive(ctx);
                            }

                            @Override
                            public void channelInactive(ChannelHandlerContext ctx) throws Exception {
                                // 當連線關閉時，釋放 EventLoopGroup
                                if (!closeAfterSend) {
                                    bossWorker.shutdownGracefully();
                                }
                                super.channelInactive(ctx);
                            }
                        });
                    }
                })
                .connect(new InetSocketAddress(target, HIBA_PORT));

        channelFuture.await();

        if (!channelFuture.isSuccess()) {
            throw new Exception(channelFuture.cause());
        }

        // 等待 channel 真正變為 active 狀態，確保 pipeline 完全設置
        Channel channel = channelFuture.channel();

        // 等待 channel active，最多等待 5 秒
        long startTime = System.currentTimeMillis();
        while (!channel.isActive() && (System.currentTimeMillis() - startTime) < 5000) {
            Thread.sleep(10);
        }

        if (!channel.isActive()) {
            throw new Exception("Channel failed to become active within 5 seconds");
        }

        // 再給一點時間讓 pipeline 處理完成
        Thread.sleep(50);

        if (closeAfterSend) {
            // 短連線模式：等待發送完成後關閉
            // 注意：訊息已經在 channelActive 中發送了，這裡只需要等待關閉
            try {
                channelFuture.channel().closeFuture().await();
            } finally {
                bossWorker.shutdownGracefully();
            }
        }
        // 長連線模式：不在這裡等待，讓連線保持開啟
        // EventLoopGroup 的釋放交給 channelInactive 處理
        // 或者由接收到 RequestFinishMessage 的 handler 負責關閉 channel
    }

    @Sharable
    private class MulticastBrokerSelector extends ChannelInboundHandlerAdapter implements Runnable {

        private final Map<String, Float> scoreMap = new ConcurrentHashMap<>();
        private final Map<String, Float> sameTierNodesCheck = new ConcurrentHashMap<>();
        // private boolean localBroker = false;
        private final boolean tcpScanning = HiBAInitial.offlineBrokerScan;
        private float score = 0;
        private int sameTierNodesCheckTimeout = 0;
        private int isClientAndNoBrokerBroadcastTimeout = 0;
        private int RecheckAcctBrokerListTimeIntervals = 0;
        private int msgCount = 0;
        private int msgCount1 = 0;
        private int clientIdleCount = 0;
        public final Map<String, String> sameTierNodes = new ConcurrentHashMap<>();

        public MulticastBrokerSelector() {
            File scoreFile = new File("./device/score.json");
            Map<String, Object> map = JsonFileUtil.ReadFile(scoreFile).toMap();
            logger.atInfo().addKeyValue("score", map.get("score")).log("CPU score from file: {}", map.get("score"));
            float cpuScore = Float.parseFloat((String) map.get("score"));
            // env.json HiBANetwork.brokerPriority 優先於 CPU 分數（score.json 每次啟動都會重算、覆寫）
            int priority = MulticastController.brokerPriority("./env.json");
            score = MulticastController.electionScore(priority, cpuScore);
            if (priority > 0) {
                logger.atInfo().log(
                        "Broker priority {} (env.json HiBANetwork.brokerPriority), CPU score {} -> election score {}",
                        priority,
                        cpuScore,
                        score);
            }
            localScore = score;
            // score = ThreadLocalRandom.current().nextLong(100);
        }

        public float getScore() {
            return score;
        }

        // public void setLocalBroker(boolean localBroker) {
        // this.localBroker = localBroker;
        // }

        @Override
        public void run() {
            logger.atInfo().log("Broker Selector Start");

            AtomicBoolean isFindBroker = new AtomicBoolean(false);
            int blackListClearCount = 0;
            boolean resetEvent = true;

            /*
             * 清除反向通道背景程序 與 清除反向ssh PubKey。
             * 該部分這邊先這樣寫是因為，若節點設定為固定broker模式，不會執行init，進而導致不會清除這些設定。
             * 之後要把這部分改到HiBAInitial內。
             */
            clearReverseChannel();
            setChannelPubKey("clear");

            while (true) {
                delay(1);

                String currentMode = MulticastController.getMode();

                if (currentMode.equals("init")) {
                    isFindBroker.set(false);
                }

                if (isFindBroker.get()) {
                    continue;
                }

                switch (MulticastController.getMode()) {
                    case "init":
                        blackListClearCount += 1;
                        if (blackListClearCount >= 10) {
                            blackListClearCount = 0;
                            blackList.clear();
                        }
                        if (resetEvent) {
                            // 本機原本是連上上層的 broker，現在回到選舉：反向通道要關，連上層的連線也要關。
                            // 只關通道的話，上層仍把本機當下層 broker（往已關閉的通道送檔被拒），
                            // 本機再當上 broker 時也因為 brokerChannel 還在而不會重新連上層、重建通道。
                            Channel upper = brokerChannel;
                            brokerChannel = null;
                            if (upper != null) {
                                logger.atInfo().log("Not a broker any more: closing the connection to the upper broker");
                                upper.close();
                            }
                            clearReverseChannel();
                            setChannelPubKey("clear");
                            resetEvent = false;
                        }
                        scoreMap.clear();
                        stepDownTarget.set(null); // 上一任 broker 期間殘留的讓位要求不再有效
                        break;

                    case "connection":
                        for (Map.Entry<String, Object> pair : mulitcastMap.entrySet()) {
                            sameTierNodes.put(pair.getKey(), (String) pair.getValue());
                        }
                        scoreMap.put(localName, getScore());
                        logger.atInfo().log("Start Broker Election.");
                        logger.atInfo().addKeyValue("localScore", score).log("Local Score : {}", score);

                        sameTierNodes.forEach((name, host) -> { // TCP send local score.
                            try {
                                ScorePublishResponse response = (ScorePublishResponse) sendMessage(
                                        host, new ScorePublishMessage(name, score)); // API -> ScorePublishMessage:
                                // Broker選舉時，向其他節點發出自身分數的訊息
                                if (response != null) {
                                    scoreMap.put(name, response.getScore());
                                    sameTierNodesCheck.put(name, response.getScore()); // return score received.
                                }
                            } catch (Exception e) {
                                logger.atInfo().log("Can't Send Score Message To {}", name);
                            }
                        });
                        logger.atInfo().log("Score list : {}", scoreMap);
                        if (!(sameTierNodes.keySet()).equals(sameTierNodesCheck.keySet())) { // Check all node scores
                            // received.
                            sameTierNodesCheckTimeout += 1;
                            if (sameTierNodesCheckTimeout >= 3) { // timeout sec = 3s
                                sameTierNodes.clear();
                                sameTierNodesCheck.clear();
                                mulitcastMap.clear();
                                MulticastController.startMulticastTime = 0;
                                MulticastController.setMode("init");
                                logger.atInfo().log("SameTier nodes check timeout.");
                            }
                            break;
                        }
                        String highestScoreNodeName = compareMap(scoreMap);
                        MulticastController.setScoreMap(scoreMap);
                        MulticastController.setHighestScoreNodeName(highestScoreNodeName);
                        logger.atInfo().log("Highest Score Node Name : {}", highestScoreNodeName);
                        break;

                    case "highestScoreBroadcast":
                        break;

                    case "isBroker":
                        Map.Entry<String, String> winner = stepDownTarget.getAndSet(null);
                        if (winner != null) {
                            stepDownTo(winner);
                            break;
                        }
                        // 根網段的 broker 就是 accounting server（AcctRoleManager 負責啟用），沒有上層要找
                        if (AcctRole.isRootTier() && !AcctRole.dedicatedAcctAlive()) {
                            break;
                        }
                        ArrayList<String> acctResponseBrokerList = new ArrayList<>(); // accounting server response all
                        // broker host list.
                        ArrayList<String> mightUpperBroker = new ArrayList<>(); // Filter acctResponseBrokerList by
                        // gateway.
                        // setLocalBroker(true);
                        /*
                         * 1. Get the broker list of accounting server
                         * 2. Set accounting server heartbeat channel.
                         * ** If localNode is a broker, parameter: 'brokerInformation' will be set to
                         * 'Accounting server'.
                         */
                        if (accountingServerChannel == null) {
                            // 目前的 accounting server：設定的位址，或接手的根網段 broker（AcctRole）
                            String acctHost = AcctRole.currentAcct();
                            if (acctHost != null) {
                                accountingServerHost = acctHost;
                            }
                            brokerInformation.put("ip", accountingServerHost);
                            try {
                                if (acctHost == null) {
                                    throw new IllegalStateException("accounting server not found");
                                }
                                GetBrokerListResponse response =
                                        (GetBrokerListResponse) sendMessage(acctHost, new GetBrokerList());
                                if (response != null) {
                                    acctResponseBrokerList = response.getBrokerList();
                                    logger.atInfo().log(
                                            "Received broker list: {} (EKs for {})",
                                            acctResponseBrokerList,
                                            response.getBrokerEks().keySet());
                                    PeerPins.pinBrokerList(response.getBrokerEks());
                                    ChannelFuture connectFuture =
                                            connectTo(clientBootstrap, acctHost, AcctRole.acctPort());
                                    if (accountingServerChannel != null) {
                                        accountingServerChannel.close();
                                    }
                                    accountingServerChannel = connectFuture.channel();
                                } else {
                                    msgCount += 1;
                                    if (msgCount >= 5) {
                                        logger.atInfo().log(
                                                "Can't connect to Accounting Server {}", accountingServerHost);
                                        msgCount = 0;
                                    }
                                    AcctRole.invalidate();
                                    brokerInformation.clear();
                                }
                            } catch (Exception e) {
                                msgCount += 1;
                                if (msgCount >= 5) {
                                    logger.atInfo().log("Can't connect to Accounting Server {}", accountingServerHost);
                                    msgCount = 0;
                                }
                                AcctRole.invalidate();
                                brokerInformation.clear();
                            }
                        }
                        if (CrossSite.get().hasUpper()) {
                            // 跨網路站點：直接連 env.json CrossSite.upperBrokers（不用 traceroute 與 broker 清單比對）
                            if (brokerChannel == null && associateConfiguredUpper()) {
                                resetEvent = true;
                            }
                            break;
                        }
                        if (AcctRole.isRootTier()) {
                            // 根網段（與 accounting server 同網段）的 broker 沒有上層：只需要上面的 accounting server 連線，
                            // 不再用 broker 清單找上層（以前每分鐘寫一次 "Could not find the Upper layer Broker"）
                            break;
                        }
                        if (accountingServerChannel == null & brokerChannel == null) {
                            if (tcpScanning) {
                                logger.atInfo().log(
                                        "Can't connect to Accounting Server {}, Start the upper layer scanning program.",
                                        accountingServerHost);
                                String upperGateway = Traceroute.doTraceroute();
                                ArrayList<String> upperLayerAddress = Traceroute.checkUpperNATAddress(upperGateway);
                                logger.atInfo().log("upperGateway: {} live host: {}", upperGateway, upperLayerAddress);
                                if (!upperLayerAddress.isEmpty()) {
                                    // watchdogTimer watchdog = new watchdogTimer();
                                    for (String targetIP : upperLayerAddress) {
                                        try {
                                            lowerBrokerScansResponse upperResponse = (lowerBrokerScansResponse)
                                                    sendMessage(targetIP, new lowerBrokerScansMessage());
                                            if (upperResponse != null) {
                                                logger.atInfo().log(
                                                        "Find the upper layer broker {}",
                                                        upperResponse.getBrokerAddress());
                                                // 這部份剛測試完, 與下面正常連線到ACCT的程式碼一樣, 之後整理
                                                String mightBroker = upperResponse.getBrokerAddress();
                                                ChannelFuture connectFuture =
                                                        connectToBroker(clientBootstrap, mightBroker);
                                                String connectionTime = Long.toString(System.currentTimeMillis());
                                                String ciphertext =
                                                        AESUtil.encryptAES(HiBAInitial.pubKey, connectionTime);
                                                // watchdog.start();
                                                createReverseChannelResponse response =
                                                        (createReverseChannelResponse) sendMessage(
                                                                mightBroker,
                                                                new createReverseChannelMessage(
                                                                        ciphertext,
                                                                        HiBAInitial.sysName,
                                                                        LOCAL_IP,
                                                                        HiBAInitial.nodeName,
                                                                        connectionTime,
                                                                        usingPortSnapshot()));
                                                String brokerDeviceName = response.getUpperLayerDeviceName();
                                                String brokerIP = response.getUpperLayerAddress();
                                                String pubKey = response.getPubKey();
                                                String reConnectionTime = response.getConnectionTime();
                                                Integer port = response.getPort();
                                                String plaintext = AESUtil.decryptAES(pubKey, reConnectionTime);
                                                if (connectFuture.isSuccess()) {
                                                    // 先交給心跳執行緒再建 SSH 通道（見 associateConfiguredUpper）
                                                    if (brokerChannel != null && brokerChannel != connectFuture.channel()) {
                                                        brokerChannel.close();
                                                    }
                                                    brokerChannel = connectFuture.channel();
                                                }
                                                if (setChannelPubKey(plaintext)) {
                                                    if (createReverseChannel(brokerDeviceName, brokerIP, port)) {
                                                        logger.atInfo().log(
                                                                "Reverse channel establishment. -> {} {}:{}",
                                                                brokerDeviceName,
                                                                brokerIP,
                                                                port);
                                                        addUsingPort(port);
                                                    }
                                                }
                                                if (connectFuture.isSuccess() && response != null) {
                                                    // watchdog.stopRunning();
                                                    logger.atInfo().log(
                                                            "Connect to Upper Broker Success: {}", mightBroker);
                                                    MulticastController.endMulticastTime = System.currentTimeMillis();
                                                    logger.atInfo().log(
                                                            "> 連線成功時間: {}",
                                                            dateFormat.format(MulticastController.endMulticastTime));
                                                    long timeConsuming = MulticastController.endMulticastTime
                                                            - MulticastController.startMulticastTime;
                                                    logger.atInfo().log("> 連線總計耗時: {} sec.", timeConsuming / 1000.00);

                                                    resetEvent = true;
                                                    break;
                                                }
                                                break;
                                            }
                                        } catch (Exception e) {
                                            // e.printStackTrace();
                                            // LOGGER.info("Can't Connect to Upper layer Broker, reverse channel message
                                            // error. ");
                                            logger.atInfo().log("Can't Connect to Upper layer node: {}", targetIP);
                                            // watchdog.stopRunning();
                                        }
                                    }
                                }
                                // tcpScanning = false;
                            } else {
                                continue;
                            }
                        } else if (brokerChannel != null) {
                            continue;
                        }
                        /*
                         * Try to associate the upper layer broker from accounting server responded
                         * broker list.
                         * 1. Traceroute to get upper layer gateway address.
                         * 2. Filter broker list with upper layer gateway from accounting server
                         * responded broker list.
                         * 3. Associate upper broker.
                         *
                         * If upper layer broker is not found.
                         * 1. Periodically get the broker list from the accounting server.
                         */
                        if (acctResponseBrokerList.isEmpty() && RecheckAcctBrokerListTimeIntervals >= 5) {
                            try {
                                RecheckAcctBrokerListTimeIntervals = 0;
                                GetBrokerListResponse response =
                                        (GetBrokerListResponse) sendMessage(accountingServerHost, new GetBrokerList());
                                if (response != null) {
                                    acctResponseBrokerList = response.getBrokerList();
                                    logger.atInfo().log(
                                            "Received broker list: {} (EKs for {})",
                                            acctResponseBrokerList,
                                            response.getBrokerEks().keySet());
                                    PeerPins.pinBrokerList(response.getBrokerEks());
                                    acctResponseBrokerList.remove(LOCAL_IP);
                                }
                            } catch (Exception e) {
                            }
                        } else {
                            RecheckAcctBrokerListTimeIntervals += 1; // set timeout. For periodic judgment.
                            break;
                        }
                        if (!acctResponseBrokerList.isEmpty()) { // Traceroute -> Filter list -> Get might brokers
                            String upperGateway = Traceroute.doTraceroute();
                            // System.out.println("upperGateway: " + upperGateway);
                            if (upperGateway.contains(".")) {
                                String gatewayMask = upperGateway.substring(0, upperGateway.lastIndexOf(".")); // ex:
                                // 192.168.0.X
                                // ->
                                // 192.168.0,
                                // (mask
                                // ipv4
                                // host
                                // portion)
                                for (String address : acctResponseBrokerList) {
                                    String addressMask = address.substring(0, address.lastIndexOf("."));
                                    if (gatewayMask.equals(addressMask)) {
                                        mightUpperBroker.add(address);
                                    }
                                }
                            }

                            // Associate to upper layer broker.
                            // watchdogTimer watchdog = new watchdogTimer();
                            try {
                                for (String mightBroker : mightUpperBroker) {
                                    ChannelFuture connectFuture = connectToBroker(clientBootstrap, mightBroker);
                                    String connectionTime = Long.toString(System.currentTimeMillis());
                                    String ciphertext = AESUtil.encryptAES(HiBAInitial.pubKey, connectionTime);
                                    logger.atInfo().log(
                                            "Associate the upper layer node to confirm the upper layer broker, current node: {}",
                                            mightBroker);
                                    // watchdog.start();
                                    createReverseChannelResponse response = (createReverseChannelResponse) sendMessage(
                                            mightBroker,
                                            new createReverseChannelMessage(
                                                    ciphertext,
                                                    HiBAInitial.sysName,
                                                    LOCAL_IP,
                                                    HiBAInitial.nodeName,
                                                    connectionTime,
                                                    usingPortSnapshot()));
                                    String brokerDeviceName = response.getUpperLayerDeviceName();
                                    String brokerIP = response.getUpperLayerAddress();
                                    String pubKey = response.getPubKey();
                                    String reConnectionTime = response.getConnectionTime();
                                    Integer port = response.getPort();
                                    String plaintext = AESUtil.decryptAES(pubKey, reConnectionTime);
                                    if (connectFuture.isSuccess()) {
                                        // 先交給心跳執行緒再建 SSH 通道（見 associateConfiguredUpper）
                                        if (brokerChannel != null && brokerChannel != connectFuture.channel()) {
                                            brokerChannel.close();
                                        }
                                        brokerChannel = connectFuture.channel();
                                    }
                                    if (setChannelPubKey(plaintext)) {
                                        logger.atDebug().log("Set channel PubKey success.");
                                        logger.atDebug().log(
                                                "Create reverse channel for {} at {}:{}",
                                                brokerDeviceName,
                                                brokerIP,
                                                port);
                                        if (createReverseChannel(brokerDeviceName, brokerIP, port)) {
                                            logger.atInfo().log(
                                                    "Reverse channel establishment. -> {} {}:{}",
                                                    brokerDeviceName,
                                                    brokerIP,
                                                    port);
                                            addUsingPort(port);
                                        }
                                    }
                                    if (connectFuture.isSuccess() && response != null) {
                                        // watchdog.stopRunning();
                                        logger.atInfo().log("Connect to Upper Broker Success: {}", mightBroker);
                                        MulticastController.endMulticastTime = System.currentTimeMillis();
                                        logger.atInfo().log(
                                                "> 連線成功時間: {}",
                                                dateFormat.format(MulticastController.endMulticastTime));
                                        long timeConsuming = MulticastController.endMulticastTime
                                                - MulticastController.startMulticastTime;
                                        logger.atInfo().log("> 連線總計耗時: {} sec.", timeConsuming / 1000.00);

                                        resetEvent = true;
                                        break;
                                    }
                                }
                                if (brokerChannel == null) {
                                    msgCount1 += 1;
                                    if (msgCount1 >= 10) {
                                        logger.atInfo().log("Could not find the Upper layer Broker.");
                                        msgCount1 = 0;
                                    }
                                }
                            } catch (Exception e) {
                                // e.printStackTrace();
                                // LOGGER.info("Can't Connect to Upper layer Broker.1");
                                logger.atInfo().log(
                                        "Can't Connect to Upper layer Broker, reverse channel message error.");
                                // watchdog.stopRunning();
                            }
                            // } catch (Exception e) {
                            // e.printStackTrace();
                            // LOGGER.info("Can't Connect to Upper layer Broker, reverse channel message
                            // error.");
                            // }
                        } else {
                            logger.atInfo().log("Upper layer broker is not found.");
                        }
                        break;

                    case "isClient":
                        if (brokerInformation.isEmpty()) {
                            /*
                             * 該部份先寫成跟MulticastController的timeout一樣
                             * 因為長時間測試時，有發生疑似該部份卡住，使系統無法正常運行
                             */
                            isClientAndNoBrokerBroadcastTimeout += 1;
                            if (isClientAndNoBrokerBroadcastTimeout >= 10) {
                                isClientAndNoBrokerBroadcastTimeout = 0;
                                logger.atInfo().log("Waiting for broker broadcast timeout.");
                                MulticastController.setMode("init");
                            }
                            break;
                        }
                        String brokerHost = (String) brokerInformation.get("ip");
                        logger.atInfo().log("Broker Election Result is {}", brokerInformation);
                        try {
                            try {
                                ChannelFuture connectFuture = connectToBroker(clientBootstrap, brokerHost);
                                if (connectFuture.isSuccess()) {
                                    BROKER_IP = brokerHost;
                                    logger.atInfo().log("Connect Broker Success, broker host is {}", brokerHost);
                                    MulticastController.endMulticastTime = System.currentTimeMillis();
                                    logger.atInfo().log(
                                            "> 連線成功時間: {}", dateFormat.format(MulticastController.endMulticastTime));
                                    long timeConsuming = MulticastController.endMulticastTime
                                            - MulticastController.startMulticastTime;
                                    logger.atInfo().log("> 連線總計耗時: {} sec.", timeConsuming / 1000.00);

                                    if (brokerChannel != null) {
                                        brokerChannel.close();
                                    }
                                    brokerChannel = connectFuture.channel();
                                    isFindBroker.set(true);
                                } else {
                                    logger.atInfo().log("Can't connect Broker : {}", brokerInformation);
                                }
                            } catch (InterruptedException e) {
                                logger.atInfo().log("Can't Connect Broker : {}", brokerInformation);
                            }
                        } catch (Exception e) {
                            logger.atInfo().log("Can't Connect Broker : {}", brokerInformation);
                        }
                        if (brokerChannel != null) {
                            MulticastController.setMode("waiting");
                        } else {
                            clientIdleCount += 1;
                            if (clientIdleCount >= 3) { // Unable to connect to current broker timeout.
                                String UnableConnectBroker = (String) brokerInformation.get("nodeName");
                                if (!brokerInformation.get("ip").equals(HiBAInitial.accountingServer)) {
                                    logger.atInfo().log("{} add to block list.", UnableConnectBroker);
                                    blackList.put(UnableConnectBroker, System.currentTimeMillis());
                                }
                                clientIdleCount = 0;
                                brokerInformation.clear();
                                MulticastController.startMulticastTime = 0;
                                MulticastController.setMode("init");
                            }
                        }
                        break;
                    default:
                        break;
                }
            }
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
            if (msg instanceof SyncMessage) {

            } else if (msg instanceof ScorePublishMessage) {
                ctx.writeAndFlush(buildScorePublishResponse((ScorePublishMessage) msg));
            } else {
                super.channelRead(ctx, msg);
            }
        }

        private ScorePublishResponse buildScorePublishResponse(ScorePublishMessage msg) {
            scoreMap.put(msg.getName(), msg.getScore());
            return new ScorePublishResponse(score);
        }

        private String compareMap(Map<String, Float> map) {
            // 分數高的優先，相同時名稱小的優先（和兩個 broker 比較時的規則相同）
            return MulticastController.bestCandidate(map);
        }

        private long lastConfiguredUpperAttempt = 0;

        /**
         * 依序連 env.json CrossSite.upperBrokers 設定的上層 broker 並建立反向通道（每 5 秒最多試一輪）。
         * 上層回報的私有位址會對應到實際連上的位址，之後的 handleBrokerHost、SSH 通道都改連這個位址。
         *
         * @return 連上時回傳 true
         */
        private boolean associateConfiguredUpper() {
            long now = System.currentTimeMillis();
            if (now - lastConfiguredUpperAttempt < 5000) {
                return false;
            }
            lastConfiguredUpperAttempt = now;
            CrossSite cs = CrossSite.get();
            for (String upper : cs.upperBrokers()) {
                ChannelFuture connectFuture = null;
                try {
                    connectFuture = connectToBroker(clientBootstrap, upper);
                    if (!connectFuture.isSuccess()) {
                        logger.atInfo().log(
                                "[CrossSite] Can't connect to upper broker {}: {}",
                                upper,
                                connectFuture.cause() == null ? "" : connectFuture.cause().getMessage());
                        continue;
                    }
                    String connectionTime = Long.toString(System.currentTimeMillis());
                    String ciphertext = AESUtil.encryptAES(HiBAInitial.pubKey, connectionTime);
                    Object reply = sendMessage(
                            upper,
                            new createReverseChannelMessage(
                                    ciphertext,
                                    HiBAInitial.sysName,
                                    LOCAL_IP,
                                    HiBAInitial.nodeName,
                                    connectionTime,
                                    usingPortSnapshot()));
                    if (!(reply instanceof createReverseChannelResponse response)) {
                        logger.atInfo().log("[CrossSite] Upper broker {} did not answer the reverse channel request", upper);
                        connectFuture.channel().close();
                        continue;
                    }
                    cs.learn(response.getUpperLayerAddress(), upper, LOCAL_IP);
                    // 先交給心跳執行緒再建 SSH 通道：建通道要 6 秒，上層在區網內 3 秒沒收到心跳就會關掉這條連線
                    if (brokerChannel != null) {
                        brokerChannel.close();
                    }
                    brokerChannel = connectFuture.channel();
                    Integer port = response.getPort();
                    String plaintext = AESUtil.decryptAES(response.getPubKey(), response.getConnectionTime());
                    if (setChannelPubKey(plaintext)
                            && createReverseChannel(response.getUpperLayerDeviceName(), upper, port)) {
                        logger.atInfo().log(
                                "Reverse channel establishment. -> {} {}:{}",
                                response.getUpperLayerDeviceName(),
                                upper,
                                port);
                        addUsingPort(port);
                    }
                    logger.atInfo().log(
                            "[CrossSite] Connected to upper broker {} (it reports address {})",
                            upper,
                            response.getUpperLayerAddress());
                    return true;
                } catch (Exception e) {
                    logger.atInfo().log("[CrossSite] Can't associate upper broker {}: {}", upper, e.toString());
                    if (connectFuture != null && connectFuture.isSuccess()) {
                        connectFuture.channel().close();
                    }
                }
            }
            return false;
        }

        private boolean createReverseChannel(String clientDeviceName, String clientAddress, Integer port) {
            // 使用ReverseSSHTunnelManager建立SSH隧道
            logger.atInfo().log(
                    "Creating SSH tunnel to {} ({}:{}) for device: {}",
                    clientAddress,
                    clientAddress,
                    port,
                    clientDeviceName);

            // 上層 broker 回傳的是它的作業系統帳號（HiBAInitial.sysName）。以前寫死 "user"，
            // 只有上層剛好用 user 帳號（例如 Pi）才建得起來，其他帳號（例如 VM 的 abcd）會失敗
            String sshUser = clientDeviceName != null && !clientDeviceName.isBlank() ? clientDeviceName : "user";
            boolean result = sshTunnelManager.createTunnel(
                    String.valueOf(HiBAInitial.DATA_PORT), // local port
                    String.valueOf(port), // remote port
                    sshUser, // SSH user
                    CrossSite.get().resolve(clientAddress), // SSH host（跨網路時改連對應的位址）
                    CrossSite.get().sshPort());

            if (!result) {
                logger.atError().log("Failed to create SSH tunnel to {}:{}", clientAddress, port);
                return false;
            }

            ResourceCleanupManager.getManager().addNetworkConnectionResource(sshTunnelManager, "Reverse SSH Manager");
            return true;
        }

        private void clearReverseChannel() {
            logger.atInfo().log("Closing SSH tunnel");
            sshTunnelManager.close();
        }

        /*
         * 同網段的另一個 broker 勝出：本機放棄 broker 身分，回到 init 重新加入。
         * 勝出的 broker 會回應本機的 init 廣播，本機就成為它底下的節點；
         * 本機原本的下層節點連線被關閉後，3 秒內會偵測到 broker 斷線，回到 init，同樣加入勝出的 broker。
         */
        private void stepDownTo(Map.Entry<String, String> winner) {
            logger.atInfo()
                    .addKeyValue("winnerName", winner.getKey())
                    .addKeyValue("winnerIP", winner.getValue())
                    .log("Another broker {} ({}) wins, local broker steps down and rejoins.",
                            winner.getKey(), winner.getValue());
            MulticastController.startMulticastTime = 0;
            blackList.remove(winner.getKey()); // 主動讓位給它：重新選舉時要能接受它的廣播
            MulticastController.setMode("init"); // 先改模式，之後關連線觸發的事件就不會再當成 broker 處理
            sameTierNodes.clear();
            sameTierNodesCheck.clear();
            mulitcastMap.clear();
            brokerInformation.clear();

            Channel acct = accountingServerChannel;
            accountingServerChannel = null;
            if (acct != null && acct.isActive()) {
                // 最後一則訊息：讓 accounting server 記下這次讓位（節點狀態頁），送完再關閉
                acct.writeAndFlush(new BrokerStepDownNotice(localName, LOCAL_IP, winner.getKey(), winner.getValue()))
                        .addListener(ChannelFutureListener.CLOSE);
            } else if (acct != null) {
                acct.close();
            }
            Channel upper = brokerChannel;
            brokerChannel = null;
            if (upper != null) {
                upper.close();
            }
            clearReverseChannel();
            setChannelPubKey("clear");
            new ArrayList<>(clients.keySet()).forEach(Channel::close);
        }

        private boolean runCommand(String cmd) {
            try {
                boolean state = false;
                logger.atInfo().log("Executing command: {}", cmd);

                Runtime runtime = Runtime.getRuntime();
                Process proc = runtime.exec(cmd);

                // Read stdout
                InputStream inputStream = proc.getInputStream();
                InputStreamReader readStream = new InputStreamReader(inputStream);
                BufferedReader buffReader = new BufferedReader(readStream);

                // Read stderr
                InputStream errorStream = proc.getErrorStream();
                InputStreamReader errorReadStream = new InputStreamReader(errorStream);
                BufferedReader errorBuffReader = new BufferedReader(errorReadStream);

                StringBuilder output = new StringBuilder();
                StringBuilder errorOutput = new StringBuilder();
                String line = null;

                // Collect all stdout
                while ((line = buffReader.readLine()) != null) {
                    output.append(line).append("\n");
                    logger.atDebug().log("STDOUT: {}", line);
                    if (line.contains("true")) {
                        state = true;
                    } else if (line.contains("false")) {
                        state = false;
                    }
                }

                // Collect all stderr
                while ((line = errorBuffReader.readLine()) != null) {
                    errorOutput.append(line).append("\n");
                    logger.atWarn().log("STDERR: {}", line);
                }

                // Wait for process completion and get exit code
                int exitCode = proc.waitFor();
                logger.atDebug().log("Command '{}' finished with exit code: {}", cmd, exitCode);

                // Log summary
                if (output.length() > 0) {
                    logger.atDebug().log(
                            "Command output:\n{}", output.toString().trim());
                }
                if (errorOutput.length() > 0) {
                    logger.atWarn()
                            .log(
                                    "Command error output:\n{}",
                                    errorOutput.toString().trim());
                }

                if (state) {
                    logger.atInfo().log("Command executed successfully: {}", cmd);
                } else if (exitCode == 0 && errorOutput.length() == 0) {
                    // Command succeeded but didn't output "true"
                    state = true;
                    logger.atInfo().log("Command executed successfully (exit code 0): {}", cmd);
                } else {
                    logger.atWarn().log("Command failed or returned false: {}", cmd);
                }

                return state;
            } catch (Exception e) {
                logger.atError().setCause(e).log("Error running command '{}': {}", cmd, e.getMessage());
                return false;
            }
        }
    }

    // ============ 節點狀態報告（broker → accounting server） ============

    private NodeStatusReport buildStatusReport() {
        NodeStatusReport.NodeEntry self = new NodeStatusReport.NodeEntry(
                localName, LOCAL_IP, localEk(), summarizeResources(localResourceSource.get()));
        ArrayList<NodeStatusReport.NodeEntry> lower = new ArrayList<>();
        clients.forEach((channel, info) -> {
            String name = info.getKey();
            lower.add(new NodeStatusReport.NodeEntry(
                    name,
                    info.getValue(),
                    channel.attr(MessageTPMVerifyHandler.PEER_EK_FINGERPRINT).get(),
                    summarizeResources(nodeResourceSource.apply(name))));
        });
        return new NodeStatusReport(self, lower);
    }

    /** 本機 EK 指紋；沒有 TPM 或讀取失敗時回傳 null（下次再試） */
    private String localEk() {
        String ek = localEkFingerprint;
        if (ek == null && HiBAInitial.tpmService != null) {
            try {
                ek = HiBAInitial.tpmService.getEKFingerprint();
                localEkFingerprint = ek;
            } catch (Exception e) {
                logger.atDebug().setCause(e).log("Cannot read local EK fingerprint for node status report");
            }
        }
        return ek;
    }

    /** 專用 accounting server 的自我報告迴圈（見 {@link NodeStatusRegistry#onSelfReport}） */
    private void reportSelfLoop() {
        while (!Thread.currentThread().isInterrupted()) {
            try {
                NodeStatusRegistry.get()
                        .onSelfReport(LOCAL_IP, localEk(), summarizeResources(localResourceSource.get()));
            } catch (Exception e) {
                logger.atDebug().setCause(e).log("Failed to record accounting server self report");
            }
            delay(NODE_REPORT_INTERVAL_SEC);
        }
    }

    /** 把資源資料縮成少量「鍵 → 短字串」，避免報告過大 */
    private static Map<String, String> summarizeResources(Map<String, Object> resource) {
        Map<String, String> summary = new HashMap<>();
        if (resource == null) {
            return summary;
        }
        for (Map.Entry<String, Object> e : new HashMap<>(resource).entrySet()) {
            if (summary.size() >= RESOURCE_SUMMARY_MAX_KEYS) {
                break;
            }
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            String value = String.valueOf(e.getValue());
            if (value.length() > RESOURCE_SUMMARY_MAX_CHARS) {
                value = value.substring(0, RESOURCE_SUMMARY_MAX_CHARS) + "…";
            }
            summary.put(e.getKey(), value);
        }
        return summary;
    }

    /**
     * 根網段的 broker 擔任 accounting server（見 {@link AcctRole}）：
     * 本機在根網段、是 broker、而且設定的位址上沒有專用的 accounting server 時啟用；
     * 讓位或不再是 broker 時關閉，各 broker 的 acct 連線斷掉後會重新找到新的 accounting server。
     */
    private class AcctRoleManager implements Runnable {

        private ServerHandle acctServer;
        private boolean ntpStarted = false;
        private int bindFailures = 0;

        @Override
        public void run() {
            while (true) {
                delay(1);
                try {
                    boolean rootTier = AcctRole.isRootTier();
                    // 根網段的每台都定期確認專用 accounting server 是否還在（AcctRole.knownAcct 會用到）
                    boolean dedicated = rootTier && AcctRole.dedicatedAcctAlive();
                    boolean want = rootTier && !dedicated && "isBroker".equals(MulticastController.getMode());
                    if (want && !AcctRole.isActing()) {
                        startActing();
                    } else if (!want && AcctRole.isActing()) {
                        stopActing();
                    }
                } catch (Exception e) {
                    logger.atWarn().setCause(e).log("Accounting server role check failed");
                }
            }
        }

        private void startActing() throws InterruptedException {
            ServerHandle server = startServer(new InetSocketAddress("0.0.0.0", AcctRole.acctPort()), true);
            if (!server.awaitBound()) {
                if (bindFailures++ % 30 == 0) {
                    logger.atWarn().log("Cannot listen on accounting server port {}", AcctRole.acctPort());
                }
                return;
            }
            bindFailures = 0;
            acctServer = server;
            NodeStatusRegistry.get().enableActing(localName, LOCAL_IP, tpmDeviceRegistryService);
            AcctRole.setActing(true);
            if (!ntpStarted) {
                ntpStarted = true;
                new Thread(new NTPServer(), "ntp-server").start(); // 和專用 accounting server 一樣提供對時（port 9081）
            }
            logger.atInfo().log("This node ({}) is now the accounting server (top-level broker).", LOCAL_IP);
        }

        private void stopActing() {
            AcctRole.setActing(false);
            NodeStatusRegistry.get().disable();
            if (acctServer != null) {
                acctServer.close(); // 關掉 acct port 與其上所有 broker 的 acct 連線
                acctServer = null;
            }
            acctLowerBroker.clear();
            synchronized (brokerList) {
                brokerList.clear();
                brokerEks.clear();
            }
            logger.atInfo().log("This node is no longer the accounting server.");
        }
    }

    @Sharable
    private class AcctServerKeepAliver extends SimpleChannelInboundHandler<AccountingTestResponse>
            implements Runnable { // broker
        // Associate
        // to
        // Accounting
        // server
        // heartbeat.

        private final AtomicInteger responseTimeoutSec = new AtomicInteger(0);
        private final AccountingTestMessage accountingTestMessage = new AccountingTestMessage();
        private int msgCount = 0;
        private int msgCount1 = 0;
        private int reportTick = NODE_REPORT_INTERVAL_SEC - 1; // 連上之後馬上送第一份報告

        @Override
        public void run() {
            logger.atInfo().log("Accounting Server heartbeat Start");
            while (true) {
                delay(1);

                // 本機就是 accounting server（根網段的 broker）：不連自己，報告直接寫進本機的節點表
                if (AcctRole.isActing()) {
                    Channel old = accountingServerChannel;
                    accountingServerChannel = null;
                    if (old != null) {
                        old.close();
                    }
                    if (++reportTick >= NODE_REPORT_INTERVAL_SEC) {
                        reportTick = 0;
                        try {
                            NodeStatusRegistry.get().onReport(buildStatusReport(), localEk(), LOCAL_IP);
                        } catch (Exception e) {
                            logger.atDebug().setCause(e).log("Failed to record local status report");
                        }
                    }
                    continue;
                }

                if (accountingServerChannel == null) {
                    reportTick = NODE_REPORT_INTERVAL_SEC - 1;
                    continue;
                }

                try {
                    ChannelFuture testFuture = accountingServerChannel.writeAndFlush(accountingTestMessage);
                    testFuture.await();
                } catch (InterruptedException e) {
                }

                // 節點狀態頁：每 NODE_REPORT_INTERVAL_SEC 秒報告本 broker 與下層節點
                if (++reportTick >= NODE_REPORT_INTERVAL_SEC) {
                    reportTick = 0;
                    Channel acct = accountingServerChannel;
                    if (acct != null && acct.isActive()) {
                        try {
                            acct.writeAndFlush(buildStatusReport());
                        } catch (Exception e) {
                            logger.atDebug().setCause(e).log("Failed to send node status report");
                        }
                    }
                }

                int times = responseTimeoutSec.getAndIncrement();

                if (times >= CrossSite.get().keepaliveMisses(accountingServerChannel)) {
                    msgCount += 1;
                    msgCount1 += 1;
                    try {
                        if (msgCount >= 3) {
                            logger.atInfo().log(
                                    "Accounting Server Lost Connect, try to reconnecting to Accounting server.");
                            msgCount = 0;
                        }
                        accountingServerChannel.close();
                        accountingServerChannel = null;
                        // accounting server 可能換人了（原本的 broker 離線、根網段選出新的）：重新找
                        AcctRole.invalidate();
                        String acctHost = AcctRole.currentAcct();
                        if (acctHost == null) {
                            continue; // 找不到；選 broker 的流程會繼續重試
                        }
                        accountingServerHost = acctHost;
                        ChannelFuture connectFuture = connectTo(clientBootstrap, acctHost, AcctRole.acctPort());
                        if (connectFuture.isSuccess()) {
                            accountingServerChannel = connectFuture.channel();
                            responseTimeoutSec.set(0);
                            times = 0;
                            logger.atInfo().log("Connected success.");
                        } else {
                            if (msgCount1 >= 5) {
                                logger.atInfo().log("Connection failed.");
                                msgCount1 = 0;
                            }
                        }
                    } catch (InterruptedException | NullPointerException e) {
                    }
                }
            }
        }

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, AccountingTestResponse msg) {
            responseTimeoutSec.set(0);
        }
    }

    @Sharable
    private class AcctClientKeepAliver extends SimpleChannelInboundHandler<AccountingTestMessage> implements Runnable {

        public final Map<Channel, AtomicInteger> counter = new ConcurrentHashMap<>();
        private final AccountingTestResponse response = new AccountingTestResponse();

        @Override
        public void run() {
            logger.atInfo().log("Lower Broker heartbeat.");
            while (true) {
                delay(1);

                // clear die channel
                Set<Channel> counterSet = new HashSet<>(counter.keySet());
                Set<Channel> clientSet = new HashSet<>(acctLowerBroker.keySet());
                counterSet.removeAll(clientSet);
                counter.keySet().removeAll(counterSet);
                // 先建好新的清單再一次換上（不在持有鎖時關連線，避免和 Netty 執行緒互等）
                ArrayList<String> newList = new ArrayList<>();
                Map<String, String> newEks = new HashMap<>();
                Set<String> ambiguous = new HashSet<>();

                // keep alive count
                acctLowerBroker.forEach((channel, info) -> {
                    if (counter.containsKey(channel)) {
                        int lostConnectSec = counter.get(channel).incrementAndGet();
                        if (lostConnectSec >= CrossSite.get().keepaliveMisses(channel)) {
                            try {
                                channel.close().sync();
                            } catch (InterruptedException e) {
                                // TODO Auto-generated catch block
                                e.printStackTrace();
                            }
                        } else {
                            String address = info.toString().split("=")[1];
                            newList.add(address);
                            String ek = peerEk(channel);
                            if (ek != null && !ambiguous.contains(address)) {
                                String other = newEks.putIfAbsent(address, ek);
                                if (other != null && !other.equalsIgnoreCase(ek)) {
                                    // 不同站點的 broker 用了同一個私有位址：這個位址不帶 EK（下層只做 C1 的檢查）
                                    newEks.remove(address);
                                    ambiguous.add(address);
                                }
                            }
                        }
                    } else {
                        counter.put(channel, new AtomicInteger(0));
                    }
                });
                // 根網段的 broker 代理 accounting server 時，它自己也是 broker 清單的一員：
                // 第二層的 broker 要靠這份清單比對出它是上層
                if (AcctRole.isActing() && LOCAL_IP != null && !newList.contains(LOCAL_IP)) {
                    newList.add(LOCAL_IP);
                    String self = selfEk();
                    if (self != null && !ambiguous.contains(LOCAL_IP)) {
                        newEks.put(LOCAL_IP, self);
                    }
                }
                synchronized (brokerList) {
                    brokerList.clear();
                    brokerList.addAll(newList);
                    brokerEks.clear();
                    brokerEks.putAll(newEks);
                }
            }
        }

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, AccountingTestMessage msg) {
            Channel clientChannel = ctx.channel();
            if (counter.containsKey(ctx.channel())) {
                counter.get(clientChannel).set(0);
            }
            clientChannel.writeAndFlush(response);
        }
    }

    @Sharable
    private class BrokerKeepAliver extends SimpleChannelInboundHandler<TestResponse>
            implements Runnable { // 下層對Broker連線
        // => 心跳檢測

        private String brokerName = "";
        private final AtomicInteger responseTimeoutSec = new AtomicInteger(0);
        private final TestMessage testMessage = new TestMessage();
        private int updateDeviceInfoCount = 0;

        public void setBrokerName(String brokerName) {
            this.brokerName = brokerName;
        }

        @Override
        public void run() {
            logger.atInfo().log("Broker Keep Alive Start");
            while (true) {
                delay(1);

                Channel ch = brokerChannel; // 其他執行緒可能隨時把 brokerChannel 設成 null
                if (ch == null) {
                    continue;
                }

                try {
                    ChannelFuture testFuture = ch.writeAndFlush(testMessage);
                    testFuture.await();
                } catch (InterruptedException e) {
                }

                int times = responseTimeoutSec.getAndIncrement();

                // HiBA v3實驗用, 向Broker傳遞當前設備硬體資訊
                if (HiBAInitial.updateDeviceInfo & updateDeviceInfoCount >= HiBAInitial.updateDeviceInfoFrequency) {
                    // ArrayList<ArrayList<Object>> deviceInfo = new ArrayList<>();
                    // ArrayList<Object> getRateInfo = new ArrayList<>();
                    // Map<String, Object> getRate = CPUUsageRate.getCPURate();
                    // getRate.put("nodeName", HiBAInitial.nodeName);
                    // getRateInfo.add(getRate);
                    // deviceInfo.add(getRateInfo);
                    ArrayList<Object> deviceInfo = new ArrayList<>();
                    Map<String, Object> getRate = CPUUsageRate.getCPURate();
                    getRate.put("nodeName", HiBAInitial.nodeName);
                    deviceInfo.add(getRate.toString());

                    App.nodeResource.put("deviceInfo", deviceInfo);

                    logger.atInfo()
                            .addKeyValue("nodeResource", App.nodeResource)
                            .log("App.nodeResource: {}", App.nodeResource);
                    ch.writeAndFlush(new ResourceUpdateMessage(App.nodeResource));
                    updateDeviceInfoCount = 0;
                } else {
                    updateDeviceInfoCount += 1;
                }

                if (times >= CrossSite.get().keepaliveMisses(ch)) {
                    logger.atInfo().log("Broker Lost Connect: {}", brokerName);
                    logger.atInfo().log("Find the Broker again.");
                    multicastBrokerSelector.sameTierNodes.remove(brokerName); // 這部份要改成 重啟broker選擇器,
                    // 而後還需要設計收到init廣播的群組回覆機制
                    brokerChannel = null;
                    responseTimeoutSec.set(0);
                    brokerInformation.clear();
                    MulticastController.startMulticastTime = 0;
                    if (!MulticastController.getMode().equals("isBroker")) {
                        MulticastController.setMode("init");
                    }
                }
            }
        }

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, TestResponse msg) {
            responseTimeoutSec.set(0);
        }
    }

    @Sharable
    private class ClientKeepAliver extends SimpleChannelInboundHandler<TestMessage> implements Runnable {

        public final Map<Channel, AtomicInteger> counter = new ConcurrentHashMap<>();
        private final TestResponse response = new TestResponse();

        @Override
        public void run() {
            logger.atInfo().log("Client Keep Alive Start");
            while (true) {
                delay(1);

                // clear die channel
                Set<Channel> counterSet = new HashSet<>(counter.keySet());
                Set<Channel> clientSet = new HashSet<>(clients.keySet());
                counterSet.removeAll(clientSet);
                counter.keySet().removeAll(counterSet);
                // brokerList.clear();

                // keep alive count
                clients.forEach((channel, info) -> {
                    if (counter.containsKey(channel)) {
                        int lostConnectSec = counter.get(channel).incrementAndGet();
                        if (lostConnectSec >= CrossSite.get().keepaliveMisses(channel)) {
                            try {
                                channel.close().sync();
                            } catch (InterruptedException e) {
                                // TODO Auto-generated catch block
                                e.printStackTrace();
                            }
                            // } else {
                            // String address = info.toString().split("=")[1];
                            // brokerList.add(address);
                        }
                    } else {
                        counter.put(channel, new AtomicInteger(0));
                    }
                });
            }
        }

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, TestMessage msg) {
            Channel clientChannel = ctx.channel();
            if (counter.containsKey(ctx.channel())) {
                counter.get(clientChannel).set(0);
            }
            clientChannel.writeAndFlush(response);
        }
    }
}
