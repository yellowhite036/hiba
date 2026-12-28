package org.gslab.sdns;

import io.netty.bootstrap.Bootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.serialization.ClassResolvers;
import io.netty.handler.codec.serialization.ObjectDecoder;
import io.netty.handler.codec.serialization.ObjectEncoder;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.Arrays;
import org.gslab.fileProtection.model.FileMetadata;
import org.gslab.message_hiba.FileTransferClientHandler;
import org.gslab.message_hiba.FileTransferFormat;
import org.gslab.message_hiba.FileTransferResult;
import org.gslab.model.RequestId;
import org.gslab.security.ChannelTls;
import org.gslab.security.FileTransferAuth;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class FileTransferClient {

    private static final Logger logger = LoggerFactory.getLogger(FileTransferClient.class);

    public static boolean doTransfer(
            String FilePath,
            String targetPath,
            String nodeIP,
            Channel nodeChannel,
            Integer customPort,
            RequestId requestId) {
        return doTransfer(FilePath, targetPath, nodeIP, nodeChannel, customPort, null, requestId);
    }

    /**
     * Enhanced file transfer with blockchain metadata support (TODO 8)
     *
     * @param FilePath         Source file path
     * @param targetPath       Target directory path
     * @param nodeIP           Target node IP
     * @param nodeChannel      Network channel
     * @param customPort       Custom port number
     * @param metadata         FileMetadata for blockchain verification
     * @param requestId        Request ID for tracking
     * @return true 表示接收端接受了檔案（連不上、中途斷線、接收端拒絕或雜湊不符都是 false）
     */
    public static boolean doTransfer(
            String FilePath,
            String targetPath,
            String nodeIP,
            Channel nodeChannel,
            Integer customPort,
            FileMetadata metadata,
            RequestId requestId) {
        return transfer(FilePath, targetPath, nodeIP, nodeChannel, customPort, metadata, requestId)
                .accepted();
    }

    /** 同 {@link #doTransfer}，但回傳接收端的結果與原因 */
    public static FileTransferResult transfer(
            String FilePath,
            String targetPath,
            String nodeIP,
            Channel nodeChannel,
            Integer customPort,
            FileMetadata metadata,
            RequestId requestId) {
        String targetAddress = null;
        int port;
        try {
            if (nodeChannel != null) {
                String addressFinish = nodeChannel.remoteAddress().toString().split(":")[0];
                int size = Arrays.asList(addressFinish.split("/")).size();
                if (size > 1) {
                    targetAddress = addressFinish.split("/")[size - 1];
                } else {
                    targetAddress = addressFinish.split("/")[1];
                }
            } else {
                targetAddress = nodeIP;
            }
            if (customPort != null) {
                port = customPort;
            } else {
                port = HiBAInitial.DATA_PORT;
            }
            FileTransferFormat transferFile = new FileTransferFormat();
            File file = new File(FilePath);
            String fileName = file.getName();
            transferFile.setFile(file);
            transferFile.setFileName(fileName);
            transferFile.setTargetPath(portablePath(targetPath, File.separatorChar));
            transferFile.setStartingPoint(0);

            // Set requestId for server-side logging (explicit parameter, no MDC)
            if (requestId != null) {
                transferFile.setRequestId(requestId);
            }

            // TODO 8: Set blockchain metadata if provided
            if (metadata != null) {
                transferFile.setMetadata(metadata);
            }

            // 傳輸標頭（檔案大小、SHA-256）並用 TPM 簽章，接收端驗證傳送端是鏈上登記的設備
            FileTransferAuth.sign(transferFile, file);

            logger.atInfo()
                    .addKeyValue("requestId", requestId)
                    .addKeyValue("targetAddress", targetAddress)
                    .addKeyValue("port", port)
                    .addKeyValue("filePath", FilePath)
                    .log(
                            "[DataPlane] Send to {}:{}: {}",
                            targetAddress,
                            port,
                            FilePath); //  + ":" + port + " ,target: " + targetPath
            FileTransferResult result = new FileTransferClient().connect(port, targetAddress, transferFile);
            if (!result.accepted()) {
                logger.atWarn()
                        .addKeyValue("requestId", requestId)
                        .log("[DataPlane] {} to {}:{} failed: {}", fileName, targetAddress, port, result.reason());
            } else if (result.reason() != null) {
                logger.atInfo()
                        .addKeyValue("requestId", requestId)
                        .log("[DataPlane] {} to {}:{} accepted with warning: {}", fileName, targetAddress, port,
                                result.reason());
            }
            return result;
        } catch (Exception e) {
            logger.atError().setCause(e).log("An exception occurred in FileTransferClient: {}", e.getMessage());
            return FileTransferResult.failed(
                    "cannot send to " + targetAddress + ": " + (e.getMessage() != null ? e.getMessage() : e));
        }
    }

    /** 送給別台的路徑一律用「/」：Windows 組出來的「\」在 Linux 上會被當成檔名的一部分。Linux 上不變 */
    static String portablePath(String path, char separator) {
        return path == null || separator != '\\' ? path : path.replace('\\', '/');
    }

    /** 傳送一個檔案並等連線結束，回傳接收端的結果 */
    public FileTransferResult connect(int port, String host, final FileTransferFormat transferFile)
            throws Exception {
        FileTransferClientHandler handler = new FileTransferClientHandler(transferFile);
        EventLoopGroup workerGroup = new NioEventLoopGroup();
        Bootstrap bootstrap = new Bootstrap();
        try {
            bootstrap
                    .group(workerGroup)
                    .channel(NioSocketChannel.class)
                    .option(ChannelOption.TCP_NODELAY, true)
                    .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, CrossSite.get().connectTimeoutMs(CrossSite.get().resolve(host)))
                    .handler(new ChannelInitializer<>() {

                        @Override
                        protected void initChannel(Channel channel) {
                            channel.pipeline().addLast(new ObjectEncoder());
                            channel.pipeline()
                                    .addLast(new ObjectDecoder(ClassResolvers.weakCachingConcurrentResolver(null)));
                            // TLS 與 TPM 身分確認（TransferSecurity.channelTls，見 ChannelTls）
                            ChannelTls.installIdentityCheck(channel.pipeline());
                            channel.pipeline().addLast(handler);
                            ChannelTls.installClient(channel.pipeline());
                        }
                    });
            // 跨網路：私有位址改連對應的位址（見 CrossSite）
            ChannelFuture future = bootstrap.connect(CrossSite.get().resolve(host), port).sync();
            future.channel().closeFuture().sync();
            FileTransferResult result = handler.result();
            return result != null ? result : FileTransferResult.failed("no result");
        } finally {
            workerGroup.shutdownGracefully();
        }
    }

    public static boolean checkConnection(String targetIP) {
        Process child;
        Boolean state = false;
        try {
            child = Runtime.getRuntime().exec("ping -I " + HiBAInitial.multicastInterface + " -c 1 -W 1 " + targetIP);
            BufferedReader info = new BufferedReader(new InputStreamReader(child.getInputStream()));
            String content;
            while ((content = info.readLine()) != null) {
                if (content.contains("ttl")) {
                    state = true;
                }
            }
            return state;
        } catch (IOException e) {
            e.printStackTrace();
            return false;
        }
    }

    public static void main(String[] args) {
        String inputFile =
                "D:/00-NKFUST/01-GSLab/HierarchicalBrokeringArchitecture/G01-SourceCode/hiba/t437k901/model/t1437k901_2022_08_12_22_14_24-useHog-useRatio/root-1.xml"; // args[0];
        String nodeIP = "127.0.0.1"; // args[1];
        String port = "8088"; // args[2];
        logger.atInfo()
                .addKeyValue("inputFile", inputFile)
                .addKeyValue("nodeIP", nodeIP)
                .log("input file: {} node IP: {}", inputFile, nodeIP);
        doTransfer(inputFile, "./receiveFile/", nodeIP, null, Integer.valueOf(port), null);
    }
}
