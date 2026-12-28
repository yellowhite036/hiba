package org.gslab.mService.multicast;

import java.net.NetworkInterface;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Map.Entry;
import java.util.concurrent.TimeUnit;
import org.gslab.sdns.AcctRole;
import org.gslab.sdns.BrokerHosts;
import org.gslab.sdns.CrossSite;
import org.gslab.sdns.HiBAInitial;
import org.gslab.sdns.HiBANetwork;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class MulticastController implements Runnable {

    /*
     *
     * Multicast 廣播機制的主控制程式，主要大流程為: Ranges -> Connection -> Associate。
     * Ranges: 尋找週遭其他節點。
     * Connection: TCP連線取得節點分數。
     * Associate: TCP連線組織為群組。
     *
     * Ranges階段，Controller設為"init"模式，會呼叫MulticastPublisher 進行群播，發出自身節點資訊，
     * 同時也會接收其他節點的init訊息，並將其他節點資訊加入初始化節點清單(initNodeList)。若群播網路
     * 中已有Broker，則該Broker會廣播Broker資訊，使其可以直接加入該Broker群組，跳過Connection階段。
     *
     * Connection階段1.，該部份由HiBANetwork負責進行TCP Socket連線，會連接至initNodeList中所有節點，
     * 並接收他們的節點分數，並且選出initNodeList中最高分的節點設定為highestScoreNodeName(Multicas
     * tController.setHighestScoreNodeName)。此時Controller發現highestScoreBroadcast不為空時，
     * Controller設為"highestScoreBroadcast"模式，廣播自身判斷的最高分節點。
     *
     * Connection階段2.，接收到其他節點判斷到的最高分節點後，進行清票，檢查大家對於最高分節點的選擇是否
     * 一致，若不同，則擇最高票的節點選為Broker。此時，若local為Broker，會將Controller設為"isBroker"
     * 模式，並發出Broker廣播，反之設為"isClient"模式。
     *
     * Associate階段，Client接收到Broker廣播時，會設定HiBANetwork.brokerInformation，並且對其進行連
     * 線。由HiBANetwork進行TCP Socket連線，加入該Broker。
     *
     */

    private static final Logger LOGGER = LoggerFactory.getLogger(MulticastController.class);
    // 根網段的節點連續這麼多輪 init 廣播（每輪約 3.5 秒）都沒人回應，就自己當 broker（見 AcctRole）
    private static final int LONE_ROOT_INIT_ROUNDS = 3;

    public static String mode = "init";
    public static final Map<String, Object> initNodeList = new HashMap<>();
    public static final Map<String, String> votingNodeList = new HashMap<>(); // Highest scoring node clearing votes.
    public static String localName = "";
    public static String highestScoreNodeName = "";
    private static final Map<String, Float> scoreMap = new HashMap<>();
    private static final int BROKER_BEACON_TICKS = 10; // 主迴圈每圈約 0.5 秒 → 約每 5 秒發一次 broker 信標
    public static boolean interfaceState = true;
    // init 時聽到的、排名比本機低的現任 broker（見 localOutranks）；最近 OUTRANKED_VALID_MS 內聽到才算
    private static volatile String outrankedBroker = null;
    private static volatile long outrankedBrokerAt = 0;
    private static final long OUTRANKED_VALID_MS = 15_000;
    public static boolean restartReceiver = true;

    public static long startMulticastTime;
    public static long endMulticastTime;
    final SimpleDateFormat dateFormat = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS");

    public void receiverController(String localName) {}

    public void run() {
        HashMap<String, Object> brokerContent = new HashMap<>();
        HashMap<String, Object> content = new HashMap<>();
        HashMap<String, Object> highestScoreInfo = new HashMap<>();
        int interfaceStatePrint = 0;
        String currentMode = "";
        int highestScoreNodeNameTimeout = 0;
        int checkVoteTimeout = 0;
        int isClientAndNoBrokerBroadcastTimeout = 0;
        int brokerBeaconTick = 0;
        int loneInitRounds = 0; // 根網段連續幾輪 init 廣播都沒有其他節點回應
        localName = HiBAInitial.nodeName;

        startMulticastTime = System.currentTimeMillis();
        LOGGER.atInfo().log("啟動廣播時間: {}", dateFormat.format(startMulticastTime));

        while (true) {
            if (startMulticastTime == 0L) {
                startMulticastTime = System.currentTimeMillis();
                LOGGER.atInfo().log("啟動廣播時間: {}", dateFormat.format(startMulticastTime));
            }

            try {
                // 判斷網路線是否被拔除, 用於觸發Multicast Receiver重新載入用
                NetworkInterface networkIntface = NetworkInterface.getByName(HiBANetwork.MULTICAST_INTERFACE);
                if (networkIntface.isUp() && !getInterfaceState()) { // 網路線插回
                    LOGGER.atInfo().log("The network interface is up and running.");
                    setInterfaceState(true);
                }
                if (!networkIntface.isUp()) { // 網路線拔除
                    if (interfaceStatePrint >= 5) {
                        LOGGER.atInfo().log("Detected that the network cable has been unplugged.");
                        interfaceStatePrint = 0;
                    }
                    interfaceStatePrint += 5;
                    setInterfaceState(false);
                    setRestartReceiver(false);
                }
            } catch (Exception e) {
            }

            currentMode = getMode();

            delay(500);

            if ("None".equals(HiBANetwork.LOCAL_IP)) {
                continue;
            }

            if (HiBAInitial.mandatoryBroker) {
                currentMode = "isBroker";
                setMode("isBroker");
            }

            switch (currentMode) {
                    // Initialization mode: range. -> Confirm the nodes in the LAN
                case "init":
                    brokerContent.clear();
                    content.clear();
                    highestScoreInfo.clear();
                    initNodeList.clear();
                    votingNodeList.clear();
                    scoreMap.clear();
                    highestScoreNodeName = "";

                    if (BrokerHosts.memberOnly()) {
                        // 設定了 brokerHosts：直接問 broker 是誰，不發 init 廣播、不參加選舉。
                        // 聽得到 broker 信標時 MulticastReceiver 也會填 brokerInformation
                        BrokerHosts.Broker found = BrokerHosts.find();
                        if (found != null) {
                            HiBANetwork.brokerInformation.put("nodeName", found.name());
                            HiBANetwork.brokerInformation.put("ip", found.ip());
                        }
                        if (HiBANetwork.brokerInformation.get("nodeName") != null
                                && HiBANetwork.brokerInformation.get("ip") != null) {
                            LOGGER.atInfo().log("Find Broker : {}", HiBANetwork.brokerInformation);
                            setMode("isClient");
                        } else {
                            delay(2000);
                        }
                        break;
                    }

                    content.put("mode", "init");
                    content.put("nodeName", localName);
                    content.put("ip", HiBANetwork.LOCAL_IP);
                    LOGGER.atInfo().log("Start Initializing Broadcast : {}", content);

                    for (int i = 0; i < HiBAInitial.initMCASTFrequency; i++) {
                        MulticastPublisher.sendMulticast(content);
                        delay(HiBAInitial.initMCASTTimeInterval);
                    }
                    String outranked = takeOutrankedBroker();
                    if (HiBANetwork.brokerInformation.isEmpty() && outranked != null) {
                        // 現任 broker 的排名比本機低（例如本機是重啟回來的原 broker）：本機直接當 broker，
                        // 現任 broker 收到本機的信標後依同一套規則讓位（handleOtherBroker），結果和重新選舉相同
                        loneInitRounds = 0;
                        LOGGER.atInfo().log(
                                "Broker {} ranks below local (score {}), local becomes the broker and it will step down.",
                                outranked,
                                HiBANetwork.localScore);
                        brokerContent.putAll(brokerBeacon());
                        for (int i = 0; i < HiBAInitial.isBrokerMCASTFrequency; i++) {
                            MulticastPublisher.sendMulticast(brokerContent);
                            delay(HiBAInitial.isBrokerMCASTTimeInterval);
                        }
                        setMode("isBroker");
                        break;
                    }
                    if (!HiBANetwork.brokerInformation.isEmpty()) {
                        String ip = (String) HiBANetwork.brokerInformation.get("ip");
                        String nodeName = (String) HiBANetwork.brokerInformation.get("nodeName");
                        if (nodeName != null) {
                            LOGGER.atInfo().log("Find Broker : {}:{}", nodeName, ip);
                            setMode("isClient");
                        } else {
                            HiBANetwork.brokerInformation.clear();
                        }
                        break;
                    }
                    delay(500);

                    if (!initNodeList.isEmpty()) {
                        loneInitRounds = 0;
                        LOGGER.atInfo().log("Start Connection Stage.");
                        setMode("connection");
                    } else if ((AcctRole.isRootTier() || CrossSite.get().hasUpper())
                            && ++loneInitRounds >= LONE_ROOT_INIT_ROUNDS) {
                        // 根網段只剩自己（其他節點都離線）：沒有人可以選舉，自己當 broker，
                        // 根網段才有 broker 擔任 accounting server、讓下層網段接上來。之後有別的節點出現，
                        // 它會收到本機的 broker 信標而加入；同網段兩個 broker 時由既有的讓位機制處理。
                        loneInitRounds = 0;
                        // 跨網路站點（設定了 CrossSite.upperBrokers）同樣：站點只有自己一台也要當 broker 連上層
                        LOGGER.atInfo().log("No other node answered in this network, local becomes the broker.");
                        brokerContent.putAll(brokerBeacon());
                        for (int i = 0; i < HiBAInitial.isBrokerMCASTFrequency; i++) {
                            MulticastPublisher.sendMulticast(brokerContent);
                            delay(HiBAInitial.isBrokerMCASTTimeInterval);
                        }
                        setMode("isBroker");
                    }
                    break;

                case "waiting":
                    break;

                case "connection":
                    // HiBANetwork performs TCP connection and judges the program.
                    // If the highest score node has been selected -> set mode = highestScoreBroadcast
                    if (highestScoreNodeName.isEmpty()) {
                        highestScoreNodeNameTimeout += 1;
                        /*
                         * 這部份可能需要加timeout判斷
                         * 因為有發生在這邊卡住的情況，判斷有可能是因為HiBANetwork
                         */
                        if (highestScoreNodeNameTimeout >= 20) {
                            LOGGER.atInfo().log("highestScoreNodeName.isEmpty Timeout.");
                            highestScoreNodeNameTimeout = 0;
                            setMode("init");
                        }
                        break;
                    }
                    setMode("highestScoreBroadcast");
                    break;

                case "highestScoreBroadcast":
                    highestScoreInfo.put("mode", "highestScoreBroadcast");
                    highestScoreInfo.put("nodeName", localName);
                    highestScoreInfo.put("highestScoreNode", getHighestScoreNodeName());
                    LOGGER.atInfo().log("Start the highest score node broadcast program : {}", highestScoreInfo);

                    for (int i = 0; i < HiBAInitial.highestScoreMCASTFrequency; i++) {
                        MulticastPublisher.sendMulticast(highestScoreInfo);
                        delay(HiBAInitial.highestScoreMCASTTimeInterval);
                    }
                    delay(1000);

                    if (!(MulticastController.getVotingNode().keySet()).equals(scoreMap.keySet())) { // 檢查是否收到清單中其他節點的分數
                        LOGGER.atInfo().log(
                                "check voting [Received/ScoreMap]: {} / {}",
                                MulticastController.getVotingNode().keySet(),
                                scoreMap.keySet());
                        checkVoteTimeout += 1;
                        if (checkVoteTimeout >= 4) { // timeout sec = 2s
                            setMode("init");
                            LOGGER.atInfo().log("Check voting node list timeout.");
                        }
                        break;
                    }
                    // if (MulticastController.getVotingNode().size() == 1) {
                    //     LOGGER.info("voting list no other nodes.");
                    //     setMode("init");
                    //     break;
                    //     // if (MulticastController.getVotingNode().keySet().iterator().next() ==
                    // HiBAInitial.nodeName) {
                    //     //     setMode("init");
                    //     //     LOGGER.info("voting list no other nodes.");
                    //     //     break;
                    //     // }
                    // }
                    String broker = voteCounting(MulticastController.getVotingNode());
                    if (broker.equals(localName)) {
                        LOGGER.atInfo().log("local is Broker.");
                        MulticastController.endMulticastTime = System.currentTimeMillis();
                        LOGGER.atInfo().log(
                                "> 當選Broker時間: {}", dateFormat.format(MulticastController.endMulticastTime));
                        long timeConsuming =
                                MulticastController.endMulticastTime - MulticastController.startMulticastTime;
                        LOGGER.atInfo().log("> 選舉總計耗時: {} sec.", timeConsuming / 1000.00);

                        brokerContent.putAll(brokerBeacon());
                        LOGGER.atInfo().log("broker broadcast : {}", brokerContent);
                        for (int i = 0; i < HiBAInitial.isBrokerMCASTFrequency; i++) {
                            MulticastPublisher.sendMulticast(brokerContent);
                            delay(HiBAInitial.isBrokerMCASTTimeInterval);
                        }
                        setMode("isBroker");
                    } else if (broker.isEmpty()) {
                        LOGGER.atInfo().log("Vote counting error.");
                        setMode("init");
                    } else {
                        setMode("isClient");
                    }
                    break;

                case "isBroker":
                    // 定期發出 broker 信標：原本 broker 只在收到 init 時才廣播，同網段的兩個 broker 永遠不會發現彼此
                    if (++brokerBeaconTick >= BROKER_BEACON_TICKS) {
                        brokerBeaconTick = 0;
                        MulticastPublisher.sendMulticast(brokerBeacon());
                    }
                    break;

                case "isClient":
                    if (HiBANetwork.brokerInformation.isEmpty()) {
                        isClientAndNoBrokerBroadcastTimeout += 1;
                        if (isClientAndNoBrokerBroadcastTimeout >= 10) {
                            isClientAndNoBrokerBroadcastTimeout = 0;
                            LOGGER.atInfo().log("Waiting for broker broadcast timeout.");
                            setMode("init");
                        }
                    }
                    break;

                default:
                    break;
            }
        }
    }

    /*
     * broker 廣播內容。score、mandatory 讓同網段的其他 broker 判斷誰該讓位（見 handleOtherBroker）。
     * 注意 converToMap 用「,」「=」切字串，所以值裡不能有這兩個字元。
     */
    public static HashMap<String, Object> brokerBeacon() {
        HashMap<String, Object> beacon = new HashMap<>();
        beacon.put("mode", "brokerBroadcast");
        beacon.put("nodeName", localName);
        beacon.put("ip", HiBANetwork.LOCAL_IP);
        beacon.put("score", String.valueOf(HiBANetwork.localScore));
        beacon.put("mandatory", String.valueOf(HiBAInitial.mandatoryBroker));
        return beacon;
    }

    /*
     * 本機是 broker 時，收到同網段另一個 broker 的廣播。
     * 兩邊用同一套規則比較，結果一定一致，只有輸的一方讓位：
     *   1. mandatoryBroker 的贏；兩邊都是 mandatory 就都不讓
     *   2. 分數高的贏（和選舉相同）
     *   3. 分數相同，nodeName 字母順序小的贏
     * 欄位缺漏或 score 格式不對的廣播（封包不完整）直接忽略，不會因此讓位。
     */
    public static void handleOtherBroker(Map<String, Object> info) {
        String otherName = (String) info.get("nodeName");
        String otherIP = (String) info.get("ip");
        String otherScoreText = (String) info.get("score");
        if (otherName == null || otherIP == null || otherScoreText == null || otherName.equals(localName)) {
            return;
        }
        float otherScore;
        try {
            otherScore = Float.parseFloat(otherScoreText);
        } catch (NumberFormatException e) {
            return;
        }
        boolean otherMandatory = "true".equals(info.get("mandatory"));
        if (otherBrokerWins(
                HiBAInitial.mandatoryBroker, HiBANetwork.localScore, localName, otherMandatory, otherScore, otherName)) {
            LOGGER.atInfo().log(
                    "Found another broker {} ({}, score {}) in the same network, it wins over local (score {}).",
                    otherName,
                    otherIP,
                    otherScore,
                    HiBANetwork.localScore);
            HiBANetwork.requestStepDown(otherName, otherIP);
        }
    }

    /** brokerPriority 每一級相當於這麼多 CPU 分數：優先權一定比 CPU 分數重要 */
    static final float PRIORITY_WEIGHT = 1_000_000f;
    static final int MAX_PRIORITY = 100;

    /**
     * env.json {@code HiBANetwork.brokerPriority}（0～100，預設 0）。同網段裡要固定當 broker 的節點
     * （例如 port forward 指向的入口）設得比其他節點高。節點的 env.json 不會被自動更新覆蓋；
     * device/score.json 則是每次啟動依 CPU 重算（devicePerformanceEvaluation），不能用來指定。
     */
    public static int brokerPriority(String envJsonPath) {
        try {
            JSONObject net = new JSONObject(Files.readString(Path.of(envJsonPath))).optJSONObject("HiBANetwork");
            int p = net == null ? 0 : net.optInt("brokerPriority", 0);
            if (p < 0 || p > MAX_PRIORITY) {
                LOGGER.atWarn().log("HiBANetwork.brokerPriority {} is out of range 0..{}, using 0", p, MAX_PRIORITY);
                return 0;
            }
            return p;
        } catch (Exception e) {
            return 0;
        }
    }

    /**
     * 選舉、信標、兩個 broker 比較用的分數：優先權 × {@link #PRIORITY_WEIGHT} ＋ CPU 分數。
     * 還是一個數字，訊息格式不變，新舊版本可以一起比較。
     */
    public static float electionScore(int priority, float cpuScore) {
        return priority * PRIORITY_WEIGHT + Math.max(0f, Math.min(cpuScore, PRIORITY_WEIGHT - 1));
    }

    /**
     * init 時收到 broker 信標：本機排名是否比這個 broker 高（同 handleOtherBroker 的規則）。
     * 欄位缺漏、格式不對、或是本機自己的信標時回傳 false（照舊加入它）。
     */
    public static boolean localOutranks(Map<String, Object> info) {
        String otherName = (String) info.get("nodeName");
        String otherScoreText = (String) info.get("score");
        if (otherName == null || otherScoreText == null || otherName.equals(localName) || BrokerHosts.memberOnly()) {
            return false; // 只當成員的節點不會取代現任 broker
        }
        float otherScore;
        try {
            otherScore = Float.parseFloat(otherScoreText);
        } catch (NumberFormatException e) {
            return false;
        }
        boolean otherMandatory = "true".equals(info.get("mandatory"));
        return !otherBrokerWins(
                HiBAInitial.mandatoryBroker, HiBANetwork.localScore, localName, otherMandatory, otherScore, otherName);
    }

    /** MulticastReceiver：init 時聽到排名比本機低的 broker */
    public static void noteOutrankedBroker(String name) {
        outrankedBroker = name;
        outrankedBrokerAt = System.currentTimeMillis();
    }

    /** 最近聽到的、排名比本機低的 broker（取出後清除）；沒有時為 null */
    static String takeOutrankedBroker() {
        String name = outrankedBroker;
        long at = outrankedBrokerAt;
        outrankedBroker = null;
        return name != null && System.currentTimeMillis() - at <= OUTRANKED_VALID_MS ? name : null;
    }

    /**
     * 選舉時從各節點分數選出 broker：分數高的優先，分數相同時名稱字母順序小的優先
     * （和 otherBrokerWins 同一套規則；以前分數相同時看 HashMap 的順序，各節點可能選出不同人，
     * 兩個 broker 比較時又用名稱，重啟後的結果和選舉不一致）。
     */
    public static String bestCandidate(Map<String, Float> scores) {
        String best = null;
        float bestScore = 0;
        for (Map.Entry<String, Float> e : scores.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            if (best == null || otherBrokerWins(false, bestScore, best, false, e.getValue(), e.getKey())) {
                best = e.getKey();
                bestScore = e.getValue();
            }
        }
        return best;
    }

    static boolean otherBrokerWins(
            boolean localMandatory,
            float localScore,
            String localName,
            boolean otherMandatory,
            float otherScore,
            String otherName) {
        if (localMandatory) {
            return false;
        }
        if (otherMandatory) {
            return true;
        }
        if (Float.compare(otherScore, localScore) != 0) {
            return otherScore > localScore;
        }
        return otherName.compareTo(localName) < 0;
    }

    public static void addInitNode(Map<String, Object> nodeInfo) {
        if (!localName.equals(nodeInfo.keySet().stream().findFirst().get())) {
            initNodeList.putAll(nodeInfo);
        }
        HiBANetwork.mulitcastMap.putAll(initNodeList);
    }

    // 設定網路線連接狀態判斷 (被拔除False或連接正常True)
    public static void setInterfaceState(Boolean state) {
        interfaceState = state;
    }

    // 獲取當前網路線連接狀態 (用介面卡狀態來判斷)
    public static boolean getInterfaceState() {
        return interfaceState;
    }

    // MulticastReceiver重啟後 設為True
    public static void setRestartReceiver(Boolean state) {
        restartReceiver = state;
    }

    // MulticastReceiver 偵測網路線被拔除用
    public static boolean getRestartReceiver() {
        return restartReceiver;
    }

    public static void setHighestScoreNodeName(String nodeName) {
        highestScoreNodeName = nodeName;
    }

    public static String getHighestScoreNodeName() {
        return highestScoreNodeName;
    }

    public static void setScoreMap(Map<String, Float> scoreList) {
        scoreMap.putAll(scoreList);
    }

    public static Map<String, Float> getScoreMap() {
        return scoreMap;
    }

    public static void addVotingNode(String nodeName, String highestScoreString) {
        votingNodeList.put(nodeName, highestScoreString);
    }

    public static HashMap<String, String> getVotingNode() {
        return (HashMap<String, String>) votingNodeList;
    }

    public static String voteCounting(HashMap<String, String> votingNodeList) {
        try {
            HashMap<String, Integer> countVotes = new HashMap<>();
            ArrayList<String> candidate = new ArrayList<>();
            for (String key : votingNodeList.keySet()) {
                candidate.add(votingNodeList.get(key));
            }

            LOGGER.atInfo().log("Candidate list : {}", candidate);

            // 點票
            for (String s : candidate) {
                if (countVotes.containsKey(s)) {
                    int formerValue = countVotes.get(s) + 1;
                    countVotes.put(s, formerValue);
                } else {
                    countVotes.put(s, 1);
                }
            }

            // 取最高票
            Collection<Integer> count = countVotes.values();
            Integer maxCount = Collections.max(count);
            String broker = "";
            for (Entry<String, Integer> entry : countVotes.entrySet()) {

                if (entry.getValue().equals(maxCount)) {
                    broker = entry.getKey();
                }
            }
            return broker;
        } catch (Exception e) {
            System.out.println("triggering vote count exception.");
            e.printStackTrace();
            return "";
        }
    }

    public static void setMode(String setMode) {
        mode = setMode;
    }

    public static String getMode() {
        return mode;
    }

    private void delay(int time) {
        try {
            TimeUnit.MILLISECONDS.sleep(time);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public static void main(String[] args) {
        setMode("init");
        new Thread(new MulticastController()).start();
        new Thread(new MulticastReceiver()).start();
    }
}
