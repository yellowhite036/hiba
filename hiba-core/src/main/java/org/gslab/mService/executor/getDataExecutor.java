package org.gslab.mService.executor;

import io.netty.channel.Channel;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.gslab.Executor;
import org.gslab.configuration.ServiceConfiguration;
import org.gslab.datasource.DataRecord;
import org.gslab.datasource.DataSourceConfig;
import org.gslab.datasource.HttpDataConnector;
import org.gslab.sdns.HiBAInitial;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * getData：在擁有資料來源的節點上，用 HTTP GET 讀本機系統的 API，回傳壓縮後的內容與雜湊。
 */
public class getDataExecutor extends Executor {

    private static final Logger logger = LoggerFactory.getLogger(getDataExecutor.class);
    private static final HttpDataConnector CONNECTOR = new HttpDataConnector();

    public getDataExecutor() {}

    public getDataExecutor(ServiceConfiguration config) {}

    @Override
    public Map<String, Object> execute(Map<String, Object> information, Channel brokerChannel) {
        return run(information, DataSourceConfig.get(), HiBAInitial.nodeName);
    }

    @Override
    public Map<String, Object> brokerExecute(Map<String, Object> information) {
        return run(information, DataSourceConfig.get(), HiBAInitial.nodeName);
    }

    static Map<String, Object> run(Map<String, Object> info, DataSourceConfig config, String nodeName) {
        long start = System.currentTimeMillis();
        Map<String, Object> res = new HashMap<>();
        res.put("serviceName", "getData");
        res.put("nodeName", nodeName);
        if (info != null && info.get("requestName") instanceof String rn) {
            res.put("requestName", rn);
        }
        if (info != null && info.get("requestId") != null) {
            res.put("requestId", info.get("requestId").toString());
        }
        String source = info != null && info.get("source") instanceof String s ? s : null;
        String path = info != null && info.get("path") instanceof String p ? p : null;
        res.put("startTime", start);
        try {
            Optional<DataSourceConfig.Source> src = config.source(source);
            if (src.isEmpty()) {
                return fail(res, "Node " + nodeName + " has no data source " + source, start);
            }
            String bad = HttpDataConnector.checkPath(src.get(), path);
            if (bad != null) {
                return fail(res, bad, start);
            }
            HttpDataConnector.Fetch f = CONNECTOR.fetch(src.get(), path, nodeName);
            if (f.status() < 200 || f.status() > 299) {
                String snippet = new String(f.body(), 0, Math.min(f.body().length, 300), StandardCharsets.UTF_8);
                return fail(res, source + " returned HTTP " + f.status() + " for " + path + ": " + snippet, start);
            }
            Map<String, Object> record = DataRecord.of(source, path, nodeName, f);
            res.put("data", record);
            res.put("success", true);
            res.put("state", true);
            long end = System.currentTimeMillis();
            res.put("endTime", end);
            res.put("exeTime", (end - start) / 1000.0);
            logger.atInfo().log("[getData] {}{} -> HTTP {}, {} bytes, sha256 {}…, {} ms",
                    source, path, f.status(), f.body().length, f.sha256().substring(0, 12), f.elapsedMs());
            return res;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return fail(res, "interrupted while reading " + source, start);
        } catch (java.net.ConnectException e) {
            return fail(res, "cannot connect to data source " + source + " on " + nodeName
                    + " (is the system running?)", start);
        } catch (java.net.http.HttpTimeoutException e) {
            return fail(res, "data source " + source + " did not answer in time", start);
        } catch (Exception e) {
            if (e.getCause() instanceof java.net.ConnectException) {
                return fail(res, "cannot connect to data source " + source + " on " + nodeName
                        + " (is the system running?)", start);
            }
            return fail(res, "reading " + source + path + " failed: " + e, start);
        }
    }

    private static Map<String, Object> fail(Map<String, Object> res, String reason, long start) {
        logger.atWarn().log("[getData] {}", reason);
        res.put("success", false);
        res.put("state", false);
        res.put("errorMessage", reason);
        res.put("error", reason);
        long end = System.currentTimeMillis();
        res.put("endTime", end);
        res.put("exeTime", (end - start) / 1000.0);
        return res;
    }
}
