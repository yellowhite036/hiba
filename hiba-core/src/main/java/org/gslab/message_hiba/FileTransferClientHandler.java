package org.gslab.message_hiba;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.util.concurrent.ScheduledFuture;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 檔案傳輸傳送端（一條連線傳一個檔案）。
 * <p>
 * 送一個區塊、等接收端回覆已收到的位元組數（Integer）再送下一塊。全部送完後等接收端的
 * {@link FileTransferResult}（檔案是否被接受）；接收端拒絕時會直接回結果並斷線。
 * 舊版接收端不會回結果：全部位元組都被確認時視為成功，等待 {@link #RESULT_TIMEOUT_MS} 後斷線。
 * </p>
 */
public class FileTransferClientHandler extends ChannelInboundHandlerAdapter {

    private static final Logger logger = LoggerFactory.getLogger(FileTransferClientHandler.class);

    /** 送完後等待接收端結果的時間 */
    public static final long RESULT_TIMEOUT_MS = 10_000;

    private static final int MIN_CHUNK = 64 * 1024;

    private final FileTransferFormat transferFile;
    private RandomAccessFile file;
    private long length;
    private int chunk;
    private long acked;
    private ScheduledFuture<?> resultTimeout;
    private volatile FileTransferResult result;

    public FileTransferClientHandler(FileTransferFormat transferFile) {
        this.transferFile = transferFile;
    }

    /** 傳輸結果；連線結束後才有值 */
    public FileTransferResult result() {
        return result;
    }

    @Override
    public void channelActive(ChannelHandlerContext ctx) {
        try {
            if (transferFile.getFile() == null || !transferFile.getFile().isFile()) {
                fail(ctx, "not a file: " + transferFile.getFile());
                return;
            }
            file = new RandomAccessFile(transferFile.getFile(), "r");
            length = file.length();
            chunk = chunkSize(length);
            acked = transferFile.getStartingPoint();
            sendFrom(ctx, acked);
        } catch (IOException e) {
            fail(ctx, "cannot read " + transferFile.getFile() + ": " + e.getMessage());
        }
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
        if (msg instanceof FileTransferResult r) {
            result = r;
            ctx.close();
        } else if (msg instanceof Integer received && received >= 0) {
            acked = received;
            if (acked < length) {
                sendFrom(ctx, acked);
            } else if (resultTimeout == null) {
                // 全部送完，等接收端比對雜湊後回結果
                resultTimeout = ctx.executor().schedule(() -> {
                    ctx.close();
                }, RESULT_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            }
        }
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        if (resultTimeout != null) {
            resultTimeout.cancel(false);
        }
        closeFile();
        if (result == null) {
            if (file != null && acked >= length) {
                result = new FileTransferResult(
                        transferFile.getTransferId(), true, "receiver did not report a result (older version)");
            } else {
                result = FileTransferResult.failed(
                        "connection closed after " + Math.max(acked, 0) + " of " + length + " bytes");
            }
        }
        super.channelInactive(ctx);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        logger.atWarn().log("[FileTransfer] Sending {} failed: {}", transferFile.getFileName(), cause.toString());
        fail(ctx, cause.toString());
    }

    private void sendFrom(ChannelHandlerContext ctx, long position) throws IOException {
        int n = (int) Math.min(chunk, length - position);
        byte[] bytes = new byte[Math.max(n, 0)];
        file.seek(position);
        file.readFully(bytes);
        transferFile.setEndPoint(bytes.length); // 空檔案送 0：接收端視為結束
        transferFile.setBytes(bytes);
        ctx.writeAndFlush(transferFile);
    }

    /** 沿用原本的分塊大小（約檔案的 1/10），但至少 64 KB，避免小於 10 bytes 的檔案分塊為 0 */
    static int chunkSize(long length) {
        int dynamicControl = (int) (length / 1024 / 1024 / 125);
        int parts = dynamicControl == 0 ? 10 : 10 * dynamicControl;
        long size = Math.max(length / parts, Math.min(length, MIN_CHUNK));
        return (int) Math.max(size, 1);
    }

    private void fail(ChannelHandlerContext ctx, String reason) {
        if (result == null) {
            result = FileTransferResult.failed(reason);
        }
        ctx.close();
    }

    private void closeFile() {
        if (file != null) {
            try {
                file.close();
            } catch (IOException e) {
                logger.atDebug().log("close failed: {}", e.getMessage());
            }
        }
    }
}
