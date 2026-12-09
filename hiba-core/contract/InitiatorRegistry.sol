// SPDX-License-Identifier: MIT
pragma solidity ^0.8.19;

/**
 * @title InitiatorRegistry
 * @notice 哪台設備（EK）可以發起哪些服務的任務。只有治理合約（HiBAGovernance，Validator 過半數核准）能修改。
 * service 為 "*" 代表全部服務。Validator 與執行節點檢查發起憑據時查 isAllowed。
 */
contract InitiatorRegistry {
    struct Grant {
        string ek;
        string service;
        bool active;
    }

    address public governance;
    /// 每次修改加一（節點用來判斷快取要不要更新）
    uint256 public version;

    Grant[] private grants;
    /// keccak256(ek, service) => 索引 + 1
    mapping(bytes32 => uint256) private indexOf;

    event Granted(string ek, string service);
    event Revoked(string ek, string service);
    event GovernanceChanged(address governance);

    modifier onlyGovernance() {
        require(msg.sender == governance, "only governance");
        _;
    }

    constructor(address governance_) {
        require(governance_ != address(0), "governance required");
        governance = governance_;
    }

    function grant(string calldata ek, string calldata service) external onlyGovernance {
        require(bytes(ek).length > 0 && bytes(service).length > 0, "ek and service required");
        bytes32 k = _key(ek, service);
        uint256 i = indexOf[k];
        if (i == 0) {
            grants.push(Grant(ek, service, true));
            indexOf[k] = grants.length;
        } else {
            require(!grants[i - 1].active, "already granted");
            grants[i - 1].active = true;
        }
        version += 1;
        emit Granted(ek, service);
    }

    function revoke(string calldata ek, string calldata service) external onlyGovernance {
        uint256 i = indexOf[_key(ek, service)];
        require(i != 0 && grants[i - 1].active, "not granted");
        grants[i - 1].active = false;
        version += 1;
        emit Revoked(ek, service);
    }

    function setGovernance(address governance_) external onlyGovernance {
        require(governance_ != address(0), "governance required");
        governance = governance_;
        emit GovernanceChanged(governance_);
    }

    function isAllowed(string calldata ek, string calldata service) external view returns (bool) {
        return _active(ek, service) || _active(ek, "*");
    }

    function grantCount() external view returns (uint256) {
        return grants.length;
    }

    function grantAt(uint256 index) external view returns (string memory ek, string memory service, bool active) {
        Grant storage g = grants[index];
        return (g.ek, g.service, g.active);
    }

    function _active(string calldata ek, string memory service) private view returns (bool) {
        uint256 i = indexOf[_key(ek, service)];
        return i != 0 && grants[i - 1].active;
    }

    function _key(string calldata ek, string memory service) private pure returns (bytes32) {
        return keccak256(abi.encode(ek, service));
    }
}
