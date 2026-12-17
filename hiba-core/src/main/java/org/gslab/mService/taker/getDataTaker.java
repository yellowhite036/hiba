package org.gslab.mService.taker;

import java.util.List;
import java.util.Map;
import org.gslab.Taker;
import org.gslab.configuration.ServiceConfiguration;
import org.gslab.datasource.DataSourceConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * getData：這一層（自己＋底下所有節點）有沒有請求的「來源/查詢」。有就在這層處理，沒有就交給上層 broker。
 */
public class getDataTaker extends Taker {

    private static final Logger logger = LoggerFactory.getLogger(getDataTaker.class);

    public getDataTaker() {}

    public getDataTaker(ServiceConfiguration config) {}

    @Override
    public boolean checkCanHandleRequest(boolean hasBroker, Map<String, Object> resourceInThisTier) {
        Map<String, Object> req = getRequestInformation();
        Object source = req == null ? null : req.get("source");
        Object query = req == null ? null : req.get("query");
        boolean ok = source instanceof String s && query instanceof String q && hasQuery(resourceInThisTier, s, q);
        logger.atInfo().log("[getData] {}/{} {} in this tier", source, query, ok ? "is" : "is not");
        return ok;
    }

    public static boolean hasQuery(Map<String, Object> resource, String source, String query) {
        return resource != null && resource.get("dataSource") instanceof List<?> l
                && l.contains(DataSourceConfig.resource(source, query));
    }
}
