// SPDX-License-Identifier: MIT
pragma solidity ^0.8.19;

/// TPMDeviceRegistry：設備是否有效、誰是它的管理員（登記設備的那把私鑰）
interface IDeviceRegistryAdmin {
    function owner() external view returns (address);

    function admins(address account) external view returns (bool);

    function isDeviceActive(string calldata ekFingerprint) external view returns (bool);
}

/**
 * @title DeviceWallets
 * @notice 治理投票用的「設備錢包 → EK」對應。HiBAGovernance 用它判斷哪個錢包代表哪台設備投票。
 *
 * - 第一次綁定（這台設備還沒有錢包）：TPMDeviceRegistry 的管理員（登記設備的同一把私鑰）。
 *   新設備的登記流程不變：登記設備、綁定錢包都由管理員做。
 * - 改綁、解除綁定（這台設備已經有錢包）：只有治理合約（Validator 過半數核准）。
 *   這樣管理員私鑰不能把已經在投票的設備換成自己的錢包、替它投票。
 * - 一個錢包只能屬於一台設備。設備在 TPMDeviceRegistry 被撤銷時綁定保留，但它不再是 Validator，不能投票。
 * - governance 由部署者設定一次（治理合約要先知道本合約的位址才能部署）；之後只能由治理合約自己更換。
 */
contract DeviceWallets {
    IDeviceRegistryAdmin public immutable deviceRegistry;
    address public immutable deployer;
    address public governance;

    mapping(string => address) private deviceWallet;
    mapping(address => string) private walletDevice;
    string[] private boundDevices;
    mapping(string => bool) private listed;

    event WalletBound(string ekFingerprint, address wallet, bool byGovernance);
    event WalletUnbound(string ekFingerprint, address wallet);
    event GovernanceChanged(address governance);

    modifier onlyGovernance() {
        require(governance != address(0) && msg.sender == governance, "only governance");
        _;
    }

    modifier onlyRegistryAdmin() {
        require(
            deviceRegistry.owner() == msg.sender || deviceRegistry.admins(msg.sender),
            "only the device registry admin"
        );
        _;
    }

    constructor(address deviceRegistry_) {
        require(deviceRegistry_ != address(0), "device registry required");
        deviceRegistry = IDeviceRegistryAdmin(deviceRegistry_);
        deployer = msg.sender;
    }

    /// 第一次由部署者設定；之後只能由目前的治理合約更換（例如換新版治理合約）
    function setGovernance(address governance_) external {
        require(governance_ != address(0), "governance required");
        if (governance == address(0)) {
            require(msg.sender == deployer, "only the deployer sets the first governance");
        } else {
            require(msg.sender == governance, "only governance");
        }
        governance = governance_;
        emit GovernanceChanged(governance_);
    }

    /// 第一次綁定：管理員。設備已經有錢包時要用 rebind（投票）
    function bind(string calldata ekFingerprint, address wallet) external onlyRegistryAdmin {
        require(deviceWallet[ekFingerprint] == address(0), "device already has a wallet; rebinding needs a governance vote");
        _bind(ekFingerprint, wallet, false);
    }

    /// 改綁：治理合約（例如設備錢包私鑰外洩、換新錢包）
    function rebind(string calldata ekFingerprint, address wallet) external onlyGovernance {
        address old = deviceWallet[ekFingerprint];
        if (old == wallet) {
            return;
        }
        if (old != address(0)) {
            delete walletDevice[old];
            delete deviceWallet[ekFingerprint];
            emit WalletUnbound(ekFingerprint, old);
        }
        _bind(ekFingerprint, wallet, true);
    }

    /// 解除綁定：治理合約（這台設備之後不能投票，直到再綁定）
    function unbind(string calldata ekFingerprint) external onlyGovernance {
        address old = deviceWallet[ekFingerprint];
        require(old != address(0), "device has no wallet");
        delete walletDevice[old];
        delete deviceWallet[ekFingerprint];
        emit WalletUnbound(ekFingerprint, old);
    }

    function getDeviceOfWallet(address wallet) external view returns (string memory) {
        return walletDevice[wallet];
    }

    function getWalletOfDevice(string calldata ekFingerprint) external view returns (address) {
        return deviceWallet[ekFingerprint];
    }

    /// 曾經綁定過的設備數（含已解除的；用 boundDeviceAt 逐一讀）
    function boundDeviceCount() external view returns (uint256) {
        return boundDevices.length;
    }

    function boundDeviceAt(uint256 index) external view returns (string memory ekFingerprint, address wallet) {
        ekFingerprint = boundDevices[index];
        wallet = deviceWallet[ekFingerprint];
    }

    function _bind(string calldata ekFingerprint, address wallet, bool byGovernance) private {
        require(wallet != address(0), "wallet required");
        require(bytes(ekFingerprint).length > 0, "EK required");
        require(deviceRegistry.isDeviceActive(ekFingerprint), "device is revoked or not registered");
        require(bytes(walletDevice[wallet]).length == 0, "wallet is already bound to a device");
        deviceWallet[ekFingerprint] = wallet;
        walletDevice[wallet] = ekFingerprint;
        if (!listed[ekFingerprint]) {
            listed[ekFingerprint] = true;
            boundDevices.push(ekFingerprint);
        }
        emit WalletBound(ekFingerprint, wallet, byGovernance);
    }
}
