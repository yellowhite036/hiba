// SPDX-License-Identifier: MIT
pragma solidity ^0.8.19;

/// ValidatorRegistry（平等制：有效的 Validator 名單）
interface IValidatorSet {
    function getValidatorSet()
        external
        view
        returns (
            uint256 version,
            uint256 required,
            string[] memory ekFingerprints,
            string[] memory domainIds,
            string[] memory endpoints
        );
}

/// 設備錢包 → EK：DeviceWallets（第一次綁定由管理員、改綁要投票）；第一版部署用 FileMetadata
interface IDeviceWallets {
    function getDeviceOfWallet(address wallet) external view returns (string memory);
}

/**
 * @title HiBAGovernance
 * @notice k-of-n 治理：有效的 Validator 每個 EK 一票，過半數核准才執行「對某個合約呼叫某個函式」。
 *
 * - 投票者：ValidatorRegistry 目前有效的 Validator；用自己的設備錢包（DeviceWallets 綁定到 EK）送交易。
 * - 一般提案：提案者自動算一票核准；核准達 floor(n/2)+1 後任何人都可以 execute。
 *   提案時記下 Validator 名單（雜湊），名單變了提案就失效（不能邊投票邊改名單）；過期（proposalLifetime）作廢；
 *   反對票多到不可能通過時直接否決。
 * - 復原提案：只有 recoveryKey 能提，recoveryDelay（預設 7 天）後才能執行，期間 Validator 過半數反對就否決。
 *   給「超過半數的 Validator 永久壞掉」時用；recoveryKey 設成 0 就沒有這條路。
 * - 本合約的參數與 recoveryKey 只能透過提案修改（onlySelf）。
 */
contract HiBAGovernance {
    uint8 public constant PENDING = 0;
    uint8 public constant EXECUTED = 1;
    uint8 public constant REJECTED = 2;
    /// 以下兩個只出現在 getProposalState（不寫進 storage）
    uint8 public constant EXPIRED = 3;
    uint8 public constant STALE = 4;

    struct Proposal {
        address target;
        bytes data;
        string description;
        string proposerEk; // 復原提案為空字串
        bytes32 setHash;
        uint256 voters;
        uint256 required;
        uint256 approvals;
        uint256 rejections;
        uint256 createdAt;
        uint256 expiresAt;
        uint256 executableAt; // 復原提案：可執行的時間；一般提案：0
        bool recovery;
        uint8 status;
    }

    IValidatorSet public immutable validators;
    IDeviceWallets public immutable wallets;
    address public recoveryKey;
    uint256 public proposalLifetime;
    uint256 public recoveryDelay;

    Proposal[] private proposals;
    /// proposalId => keccak256(EK) => 1 核准、-1 反對
    mapping(uint256 => mapping(bytes32 => int8)) private votes;

    event Proposed(uint256 indexed id, string proposerEk, address target, string description, bool recovery);
    event Voted(uint256 indexed id, string ek, bool approve);
    event Executed(uint256 indexed id);
    event Rejected(uint256 indexed id);
    event ParamsChanged(uint256 proposalLifetime, uint256 recoveryDelay);
    event RecoveryKeyChanged(address recoveryKey);

    modifier onlySelf() {
        require(msg.sender == address(this), "only via an executed proposal");
        _;
    }

    constructor(
        address validators_,
        address wallets_,
        address recoveryKey_,
        uint256 proposalLifetime_,
        uint256 recoveryDelay_
    ) {
        require(validators_ != address(0) && wallets_ != address(0), "registry address required");
        require(proposalLifetime_ >= 1 hours, "lifetime too short");
        validators = IValidatorSet(validators_);
        wallets = IDeviceWallets(wallets_);
        recoveryKey = recoveryKey_;
        proposalLifetime = proposalLifetime_;
        recoveryDelay = recoveryDelay_;
    }

    // ------------------------------------------------------------------ 提案

    function propose(address target, bytes calldata data, string calldata description)
        external
        returns (uint256 id)
    {
        require(target != address(0), "target required");
        string memory ek = _voterEk();
        (string[] memory eks, bytes32 h) = _currentSet();
        id = _push(target, data, description, ek, h, eks.length, false);
        _record(id, ek, true);
    }

    function proposeRecovery(address target, bytes calldata data, string calldata description)
        external
        returns (uint256 id)
    {
        require(recoveryKey != address(0) && msg.sender == recoveryKey, "only the recovery key");
        require(target != address(0), "target required");
        (string[] memory eks, bytes32 h) = _currentSet();
        id = _push(target, data, description, "", h, eks.length, true);
    }

    function approve(uint256 id) external {
        Proposal storage p = _open(id);
        require(!p.recovery, "recovery proposals can only be rejected");
        _record(id, _voterEk(), true);
    }

    function reject(uint256 id) external {
        _open(id);
        _record(id, _voterEk(), false);
    }

    function execute(uint256 id) external {
        Proposal storage p = _open(id);
        if (p.recovery) {
            require(block.timestamp >= p.executableAt, "recovery delay not over");
            require(p.rejections < p.required, "vetoed");
        } else {
            require(p.approvals >= p.required, "not enough approvals");
        }
        p.status = EXECUTED;
        (bool ok, bytes memory ret) = p.target.call(p.data);
        if (!ok) {
            assembly {
                revert(add(ret, 32), mload(ret))
            }
        }
        emit Executed(id);
    }

    // ------------------------------------------------------------------ 本合約的設定（只能透過提案）

    function setParams(uint256 proposalLifetime_, uint256 recoveryDelay_) external onlySelf {
        require(proposalLifetime_ >= 1 hours, "lifetime too short");
        proposalLifetime = proposalLifetime_;
        recoveryDelay = recoveryDelay_;
        emit ParamsChanged(proposalLifetime_, recoveryDelay_);
    }

    function setRecoveryKey(address recoveryKey_) external onlySelf {
        recoveryKey = recoveryKey_;
        emit RecoveryKeyChanged(recoveryKey_);
    }

    // ------------------------------------------------------------------ 查詢

    function proposalCount() external view returns (uint256) {
        return proposals.length;
    }

    function getProposalInfo(uint256 id)
        external
        view
        returns (address target, bytes memory data, string memory description, string memory proposerEk, bool recovery)
    {
        Proposal storage p = _get(id);
        return (p.target, p.data, p.description, p.proposerEk, p.recovery);
    }

    /// status：0 進行中、1 已執行、2 已否決、3 已過期、4 Validator 名單已變（要重新提案）
    function getProposalState(uint256 id)
        external
        view
        returns (
            uint8 status,
            uint256 voters,
            uint256 required,
            uint256 approvals,
            uint256 rejections,
            uint256 createdAt,
            uint256 expiresAt,
            uint256 executableAt
        )
    {
        Proposal storage p = _get(id);
        status = p.status;
        if (status == PENDING) {
            if (block.timestamp >= p.expiresAt) {
                status = EXPIRED;
            } else if (!p.recovery) {
                (, bytes32 h) = _currentSet();
                if (h != p.setHash) {
                    status = STALE;
                }
            }
        }
        return (status, p.voters, p.required, p.approvals, p.rejections, p.createdAt, p.expiresAt, p.executableAt);
    }

    /// 1 核准、-1 反對、0 還沒投
    function voteOf(uint256 id, string calldata ek) external view returns (int8) {
        _get(id);
        return votes[id][keccak256(bytes(ek))];
    }

    /// 這個錢包現在能不能投票（回傳它的 EK；不能時回傳空字串）
    function voterEkOf(address wallet) external view returns (string memory) {
        string memory ek = wallets.getDeviceOfWallet(wallet);
        if (bytes(ek).length == 0) {
            return "";
        }
        (string[] memory eks, ) = _currentSet();
        return _contains(eks, ek) ? ek : "";
    }

    // ------------------------------------------------------------------ internal

    function _push(
        address target,
        bytes calldata data,
        string calldata description,
        string memory proposerEk,
        bytes32 setHash,
        uint256 n,
        bool recovery
    ) private returns (uint256 id) {
        require(n > 0, "no active validators");
        id = proposals.length;
        Proposal storage p = proposals.push();
        p.target = target;
        p.data = data;
        p.description = description;
        p.proposerEk = proposerEk;
        p.setHash = setHash;
        p.voters = n;
        p.required = n / 2 + 1;
        p.createdAt = block.timestamp;
        p.recovery = recovery;
        if (recovery) {
            p.executableAt = block.timestamp + recoveryDelay;
            p.expiresAt = p.executableAt + proposalLifetime;
        } else {
            p.expiresAt = block.timestamp + proposalLifetime;
        }
        emit Proposed(id, proposerEk, target, description, recovery);
    }

    /// 進行中、未過期；一般提案的 Validator 名單沒有變
    function _open(uint256 id) private view returns (Proposal storage p) {
        p = _get(id);
        require(p.status == PENDING, "proposal is not pending");
        require(block.timestamp < p.expiresAt, "proposal expired");
        if (!p.recovery) {
            (, bytes32 h) = _currentSet();
            require(h == p.setHash, "validator set changed; propose again");
        }
    }

    function _record(uint256 id, string memory ek, bool approveVote) private {
        Proposal storage p = proposals[id];
        bytes32 key = keccak256(bytes(ek));
        require(votes[id][key] == 0, "already voted");
        votes[id][key] = approveVote ? int8(1) : int8(-1);
        if (approveVote) {
            p.approvals += 1;
        } else {
            p.rejections += 1;
        }
        emit Voted(id, ek, approveVote);
        // 一般提案：反對票多到不可能通過；復原提案：過半數反對＝否決
        bool dead = p.recovery ? p.rejections >= p.required : p.rejections > p.voters - p.required;
        if (dead) {
            p.status = REJECTED;
            emit Rejected(id);
        }
    }

    function _voterEk() private view returns (string memory ek) {
        ek = wallets.getDeviceOfWallet(msg.sender);
        require(bytes(ek).length > 0, "wallet not bound to a device");
        (string[] memory eks, ) = _currentSet();
        require(_contains(eks, ek), "not an active validator");
    }

    function _currentSet() private view returns (string[] memory eks, bytes32 h) {
        (, , eks, , ) = validators.getValidatorSet();
        h = keccak256(abi.encode(eks));
    }

    function _contains(string[] memory list, string memory s) private pure returns (bool) {
        bytes32 k = keccak256(bytes(s));
        for (uint256 i = 0; i < list.length; i++) {
            if (keccak256(bytes(list[i])) == k) {
                return true;
            }
        }
        return false;
    }

    function _get(uint256 id) private view returns (Proposal storage) {
        require(id < proposals.length, "no such proposal");
        return proposals[id];
    }
}
