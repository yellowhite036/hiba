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
import org.gslab.datasource.GetDataRequest;
import org.gslab.datasource.HttpDataConnector;
import org.gslab.datasource.QueryDef;
import org.gslab.datasource.ResultShaper;
import org.gslab.sdns.HiBAInitial;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * getData：在擁有資料來源的節點上執行具名查詢（查詢怎麼讀由這台的 env.json 決定），回傳整理後、壓縮的內容與雜湊。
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
        String query = info != null && info.get("query") instanceof String q ? q : null;
        String what = source + "/" + query;
        res.put("startTime", start);
        try {
            if (info != null && info.containsKey("path")) {
                return fail(res, GetDataRequest.PATH_REMOVED, start);
            }
            Optional<DataSourceConfig.Source> src = config.source(source);
            if (src.isEmpty()) {
                return fail(res, "Node " + nodeName + " has no data source " + source, start);
            }
            Optional<QueryDef> qd = src.get().query(query);
            if (qd.isEmpty()) {
                return fail(res, "Node " + nodeName + ": data source " + source + " has no query " + query
                        + " (it has " + src.get().queries().keySet() + ")", start);
            }
            if (qd.get().disabled()) {
                return fail(res, "Node " + nodeName + ": query " + what + " is disabled on this node", start);
            }
            Object paramsText = info.get("params");
            Map<String, Object> params;
            try {
                params = qd.get().checkParams(GetDataRequest.params(paramsText));
            } catch (IllegalArgumentException e) {
                return fail(res, "Invalid parameter: " + e.getMessage(), start);
            }
            HttpDataConnector.Fetch f = CONNECTOR.fetch(src.get(), qd.get(), params, nodeName);
            if (f.status() < 200 || f.status() > 299) {
                String snippet = new String(f.body(), 0, Math.min(f.body().length, 300), StandardCharsets.UTF_8);
                return fail(res, source + " returned HTTP " + f.status() + " for query " + query + ": " + snippet, start);
            }
            ResultShaper.Shaped shaped = ResultShaper.shape(qd.get(), f);
            if (shaped.unmappedValues() > 0) {
                logger.atWarn().log("[getData] {}: {} value(s) not in the fields map, returned unchanged",
                        what, shaped.unmappedValues());
            }
            Map<String, Object> record = DataRecord.of(source, qd.get(),
                    paramsText instanceof String t && !t.isBlank() ? t : null, nodeName, f, shaped);
            res.put("data", record);
            res.put("success", true);
            res.put("state", true);
            long end = System.currentTimeMillis();
            res.put("endTime", end);
            res.put("exeTime", (end - start) / 1000.0);
            logger.atInfo().log("[getData] {} -> HTTP {}, {} bytes{}, sha256 {}…, {} ms",
                    what, f.status(), shaped.body().length,
                    shaped.rows() == null ? "" : ", " + shaped.rows() + " rows",
                    String.valueOf(record.get("sha256")).substring(0, 12), f.elapsedMs());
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
            return fail(res, "reading " + what + " failed: " + e, start);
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
