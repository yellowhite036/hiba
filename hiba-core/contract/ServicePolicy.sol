// SPDX-License-Identifier: MIT
pragma solidity ^0.8.19;

/**
 * @title ServicePolicy
 * @notice 任務安全閘門的鏈上政策（docs/VALIDATOR_DESIGN.md）：服務 → 風險等級，各等級要幾個 Validator 簽章、幾人人工核准。
 * 只有治理合約（HiBAGovernance，Validator 過半數核准）能修改；部署者只在建構時登記第一批服務。
 *
 * - 等級 0～3（L0 唯讀、L1 一般、L2 會改東西、L3 危險或不可逆）。**沒有登記的服務一律當作 L3**。
 * - 等級規則：網域內 n 個 Validator 時，需要 floor(n × num / den) + 1 個簽章（1/2＝過半數、2/3＝BFT），
 *   以及 reviewers 個經人工核准的簽章；人工核准最多等 reviewTimeout 秒。
 * - 高等級的規則不能比低等級鬆（門檻、核准人數都不能較低），避免投票把 L3 改得比 L1 寬；L3 至少要 1 人核准。
 * - 每次修改 version 加一；節點用 version 判斷快取要不要更新，授權憑證也記錄用的是哪一版。
 */
contract ServicePolicy {
    uint8 public constant LEVELS = 4;
    /// 沒有登記的服務的等級（失敗時偏向安全）
    uint8 public constant UNLISTED_LEVEL = 3;

    struct Rule {
        uint8 num;
        uint8 den;
        uint8 reviewers;
    }

    address public governance;
    uint256 public version;
    uint256 public reviewTimeout;

    Rule[4] private rules;
    string[] private names;
    /// keccak256(name) => names 的索引 + 1
    mapping(bytes32 => uint256) private indexOf;
    mapping(bytes32 => uint8) private levelOfKey;

    event ServiceSet(string name, uint8 level);
    event ServiceRemoved(string name);
    event RuleSet(uint8 level, uint8 num, uint8 den, uint8 reviewers);
    event ReviewTimeoutSet(uint256 seconds_);
    event GovernanceChanged(address governance);

    modifier onlyGovernance() {
        require(msg.sender == governance, "only governance");
        _;
    }

    /// 預設規則：L0、L1 過半數；L2 BFT（2/3）；L3 BFT 且 1 人核准；核准最多等 10 分鐘
    constructor(address governance_, string[] memory initialNames, uint8[] memory initialLevels) {
        require(governance_ != address(0), "governance required");
        require(initialNames.length == initialLevels.length, "names and levels differ in length");
        governance = governance_;
        rules[0] = Rule(1, 2, 0);
        rules[1] = Rule(1, 2, 0);
        rules[2] = Rule(2, 3, 0);
        rules[3] = Rule(2, 3, 1);
        reviewTimeout = 600;
        for (uint256 i = 0; i < initialNames.length; i++) {
            _setService(initialNames[i], initialLevels[i]);
        }
        version = 1;
    }

    // ------------------------------------------------------------------ 修改（只能透過治理提案）

    /// 登記或改等級（一次可以多個，一個提案就好）
    function setServices(string[] calldata names_, uint8[] calldata levels_) external onlyGovernance {
        require(names_.length > 0 && names_.length == levels_.length, "names and levels required");
        for (uint256 i = 0; i < names_.length; i++) {
            _setService(names_[i], levels_[i]);
        }
        version += 1;
    }

    /// 移除登記（之後這個服務當作 L3）
    function removeService(string calldata name) external onlyGovernance {
        bytes32 k = keccak256(bytes(name));
        uint256 i = indexOf[k];
        require(i != 0, "service not listed");
        uint256 last = names.length;
        if (i != last) {
            string memory moved = names[last - 1];
            names[i - 1] = moved;
            indexOf[keccak256(bytes(moved))] = i;
        }
        names.pop();
        delete indexOf[k];
        delete levelOfKey[k];
        version += 1;
        emit ServiceRemoved(name);
    }

    function setRule(uint8 level, uint8 num, uint8 den, uint8 reviewers) external onlyGovernance {
        require(level < LEVELS, "level must be 0-3");
        require(den > 0 && num < den, "need 0 <= num < den");
        require(level != 3 || reviewers > 0, "level 3 needs at least 1 reviewer");
        Rule memory r = Rule(num, den, reviewers);
        if (level > 0) {
            require(_atLeast(r, rules[level - 1]), "stricter than the level below is required");
        }
        if (level + 1 < LEVELS) {
            require(_atLeast(rules[level + 1], r), "cannot be stricter than the level above");
        }
        rules[level] = r;
        version += 1;
        emit RuleSet(level, num, den, reviewers);
    }

    function setReviewTimeout(uint256 seconds_) external onlyGovernance {
        require(seconds_ >= 60 && seconds_ <= 7 days, "review timeout must be 60 s to 7 days");
        reviewTimeout = seconds_;
        version += 1;
        emit ReviewTimeoutSet(seconds_);
    }

    function setGovernance(address governance_) external onlyGovernance {
        require(governance_ != address(0), "governance required");
        governance = governance_;
        emit GovernanceChanged(governance_);
    }

    // ------------------------------------------------------------------ 查詢

    /// 服務的等級；沒有登記時回傳 (UNLISTED_LEVEL, false)
    function levelOf(string calldata name) external view returns (uint8 level, bool listed) {
        bytes32 k = keccak256(bytes(name));
        if (indexOf[k] == 0) {
            return (UNLISTED_LEVEL, false);
        }
        return (levelOfKey[k], true);
    }

    /// 網域內 n 個 Validator 時，這個等級需要的簽章數
    function requiredSignatures(uint8 level, uint256 n) external view returns (uint256) {
        require(level < LEVELS, "level must be 0-3");
        Rule storage r = rules[level];
        return (n * r.num) / r.den + 1;
    }

    function getServices() external view returns (uint256 version_, string[] memory names_, uint8[] memory levels_) {
        levels_ = new uint8[](names.length);
        for (uint256 i = 0; i < names.length; i++) {
            levels_[i] = levelOfKey[keccak256(bytes(names[i]))];
        }
        return (version, names, levels_);
    }

    function getRules()
        external
        view
        returns (uint256 version_, uint8[] memory num, uint8[] memory den, uint8[] memory reviewers, uint256 reviewTimeout_)
    {
        num = new uint8[](LEVELS);
        den = new uint8[](LEVELS);
        reviewers = new uint8[](LEVELS);
        for (uint256 i = 0; i < LEVELS; i++) {
            num[i] = rules[i].num;
            den[i] = rules[i].den;
            reviewers[i] = rules[i].reviewers;
        }
        return (version, num, den, reviewers, reviewTimeout);
    }

    // ------------------------------------------------------------------ internal

    function _setService(string memory name, uint8 level) private {
        bytes memory b = bytes(name);
        require(b.length > 0 && b.length <= 64, "service name must be 1-64 bytes");
        require(level < LEVELS, "level must be 0-3");
        bytes32 k = keccak256(b);
        if (indexOf[k] == 0) {
            names.push(name);
            indexOf[k] = names.length;
        }
        levelOfKey[k] = level;
        emit ServiceSet(name, level);
    }

    /// a 不比 b 鬆：門檻比例 ≥ 且核准人數 ≥
    function _atLeast(Rule memory a, Rule memory b) private pure returns (bool) {
        return uint256(a.num) * b.den >= uint256(b.num) * a.den && a.reviewers >= b.reviewers;
    }
}
