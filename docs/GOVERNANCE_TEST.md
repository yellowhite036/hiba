# 治理合約（HiBAGovernance）第二階段測試

## 1. 部署（2026-12-14）

| 合約 | 位址 | 說明 |
|---|---|---|
| HiBAGovernance（第二版） | `0x9488A2aBe556C4cE76A210A61594DD7867c493B8` | 提案期限 7 天、復原延遲 7 天；復原金鑰＝管理員私鑰 `0xd98f…Bac5` |
| DeviceWallets | `0x4d7d12c7421d8117225a1694948E8B2f9DCc47be` | 投票錢包表。第一次綁定由管理員私鑰；改綁、解除只能投票 |
| InitiatorRegistry | `0x648EA9615A528Bc2ac192eF315A8498D1C198589` | 沿用；由第一版治理合約的提案 #3 移交給第二版 |
| ValidatorRegistry | `0xe1F323A617E18fcf34f29550ed85e0c3E1877063` | 2026-12-15 由管理員私鑰 `transferOwnership` 交給第二版治理合約（tx `0x8820680e…`） |
| HiBAGovernance（第一版） | `0x84918124060f8922B3124942c00d409314ad0938` | 停用，不再管理任何合約 |

- 部署：`deploy/besu/deploy_governance.sh --device-registry … --copy-wallets-from <FileMetadata> --initiator-registry <現有>`，照抄 7 筆錢包綁定（5 台節點、Pi、4219C4AA）。
- jar `e2b62ba9`（2026-12-14 19:14）起，節點改用第二版治理合約。
- 合約測試（forge）29 項、單元測試 47 項全過；部署前在 Pi 上用拋棄式 anvil 鏈完整演練過。

## 2. 測試項目與結果（2026-12-15）

### G1 一台離線仍能通過 ✔
- 205 的 HiBA 和 Besu 都 `kill -STOP`（5 台出塊者剩 4 台）。
- 提案 #0 `grant 205 govtest`：173 提案、141 和 11 贊成、12 執行；鏈從 1780 長到 1785，`isAllowed` = true。
- 恢復 205 後，提案 #1 收回 govtest：173 提案、205 和 141 贊成、11 執行，`isAllowed` = false。
- **發現**：205 恢復後，它的 Besu 停在 1781（落後 4 塊），沒有自己補；直到下一個新區塊出現才一起補齊。落後期間在 205 提案，被提案前的模擬擋下（"not granted"），沒有送出錯的交易。

### G2 提案放到過期（進行中）
- 提案 #2 `grant 205 govexpire`：173 贊成、141 反對，到期 **12-22 15:00**。
- 待確認：狀態 expired、不能再投、不能執行。

### G3 復原演練：提出後被否決 ✔
- Pi 上 `sudo … bash recovery_propose.sh propose <InitiatorRegistry> <grant 205 govrecovery> "…"` → 復原提案 #3，可執行時間 12-22 15:03。
- 173 贊成 → `recovery proposals can only be rejected`。
- 141、11 反對後仍 pending；此時以復原金鑰模擬執行 → `recovery delay not over`。
- 205 第三票反對 → rejected（反對 3／門檻 3）。
- 以復原金鑰模擬執行 → `proposal is not pending`；`isAllowed(govrecovery)` = false。

### G4 交出 ValidatorRegistry ✔（2026-12-15）
- 交出前確認：鏈上沒有 AdminAdded 紀錄，管理員只有管理員私鑰。
- 交出後：owner＝治理合約、`admins(治理合約)` = true、`admins(管理員私鑰)` = false。
- 以管理員私鑰模擬：suspendValidator、setDefaultDomain → `Only admin`；addAdmin、transferOwnership → `Only owner`。
- 提案 #4 `default-domain default`（值不變、名單不變）：141 提案、205 和 12 贊成、173 執行；setVersion 3 → 4。提案 #2 仍為 pending（沒有變成 stale）。
- 之後 205 發起 getFile：141 載入名單 version 4，5 個有效簽章（需要 3），授權通過。
- `validators.sh`：owner 是合約時，list 以外的指令只印出對應的 `hiba_ctl gov` 指令並結束。

## 3. 尚未進行
- G2 到期確認（12-22 15:00 後）。
- G2 確認後：投票暫停再恢復一台 Validator（會改變名單，進行中的一般提案會變成 stale，所以排在 G2 之後）。
