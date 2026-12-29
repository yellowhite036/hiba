// SPDX-License-Identifier: MIT
pragma solidity ^0.8.19;

/// DeviceWallets：錢包屬於哪台設備（改綁要治理投票）
interface IWalletDirectory {
    function getDeviceOfWallet(address wallet) external view returns (string memory);

    function deviceRegistry() external view returns (address);
}

interface IActiveDevices {
    function isDeviceActive(string calldata ekFingerprint) external view returns (bool);
}

/**
 * @title AskLog
 * @notice 問 AI 的紀錄。只放加了隨機值的雜湊，不放問題與回答的原文；原文和隨機值留在節點上，用來對照。
 *
 * - kind 0：發問的節點寫的（問了誰、有沒有送到）；kind 1：回答的節點寫的（問題、回答、讀過的檔案）。
 * - 只有「錢包已綁定、設備仍有效」的節點能寫，寫的人由 msg.sender 決定，不能替別台寫。
 * - 寫了就不能改、不能刪；沒有管理員。
 */
contract AskLog {
    IWalletDirectory public immutable wallets;
    IActiveDevices public immutable devices;

    uint8 public constant MAX_KIND = 1;
    uint8 public constant MAX_OUTCOME = 2; // 0 完成、1 失敗、2 沒有送到或取消

    mapping(bytes32 => bytes32) private digests;
    uint256 public total;

    event AskRecorded(
        uint8 indexed kind,
        bytes32 indexed id,
        address indexed wallet,
        string device,
        string peer,
        uint8 outcome,
        uint64 happenedAt,
        bytes32 question,
        bytes32 answer,
        bytes32 context
    );

    constructor(address wallets_) {
        require(wallets_ != address(0), "wallet directory required");
        wallets = IWalletDirectory(wallets_);
        devices = IActiveDevices(IWalletDirectory(wallets_).deviceRegistry());
    }

    function record(
        uint8 kind,
        bytes32 id,
        string calldata peer,
        uint8 outcome,
        uint64 happenedAt,
        bytes32 question,
        bytes32 answer,
        bytes32 context
    ) external {
        require(kind <= MAX_KIND && outcome <= MAX_OUTCOME, "invalid kind or outcome");
        require(bytes(peer).length <= 64, "peer too long");
        string memory device = wallets.getDeviceOfWallet(msg.sender);
        require(bytes(device).length > 0 && devices.isDeviceActive(device), "not an active device wallet");
        bytes32 key = keccak256(abi.encode(msg.sender, kind, id));
        require(digests[key] == bytes32(0), "already recorded");
        digests[key] = keccak256(abi.encode(peer, outcome, happenedAt, question, answer, context));
        total++;
        emit AskRecorded(kind, id, msg.sender, device, peer, outcome, happenedAt, question, answer, context);
    }

    /// 0：鏈上沒有這筆；1：有，而且完全相同；2：有，但內容不同
    function check(
        address wallet,
        uint8 kind,
        bytes32 id,
        string calldata peer,
        uint8 outcome,
        uint64 happenedAt,
        bytes32 question,
        bytes32 answer,
        bytes32 context
    ) external view returns (uint8) {
        bytes32 d = digests[keccak256(abi.encode(wallet, kind, id))];
        if (d == bytes32(0)) {
            return 0;
        }
        return d == keccak256(abi.encode(peer, outcome, happenedAt, question, answer, context)) ? 1 : 2;
    }
}
