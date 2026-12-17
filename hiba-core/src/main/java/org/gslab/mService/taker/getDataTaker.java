package org.gslab.mService.taker;

import java.util.List;
import java.util.Map;
import org.gslab.Taker;
import org.gslab.configuration.ServiceConfiguration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * getData：這一層（自己＋底下所有節點）有沒有請求的資料來源。有就在這層處理，沒有就交給上層 broker。
 */
public class getDataTaker extends Taker {

    private static final Logger logger = LoggerFactory.getLogger(getDataTaker.class);

    public getDataTaker() {}

    public getDataTaker(ServiceConfiguration config) {}

    @Override
    public boolean checkCanHandleRequest(boolean hasBroker, Map<String, Object> resourceInThisTier) {
        Map<String, Object> req = getRequestInformation();
        Object source = req == null ? null : req.get("source");
        boolean ok = source instanceof String s && hasSource(resourceInThisTier, s);
        logger.atInfo().log("[getData] data source {} {} in this tier", source, ok ? "is" : "is not");
        return ok;
    }

    public static boolean hasSource(Map<String, Object> resource, String source) {
        return resource != null && resource.get("dataSource") instanceof List<?> l && l.contains(source);
    }
}
