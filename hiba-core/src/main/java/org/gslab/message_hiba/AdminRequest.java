package org.gslab.message_hiba;

/**
 * 管理指令，沿著 HiBA 既有的 broker／client 連線轉送（見 org.gslab.admin.AdminService）。
 * 內容是 AdminCommand 的 JSON（含操作者的 TPM 簽章），轉送的節點無法修改。
 */
public class AdminRequest extends Message {

    private static final long serialVersionUID = 1L;

    private final String commandJson;
    /** 這一跳最多可以等多久（毫秒）；往下轉送時會扣掉一段餘裕 */
    private final long budgetMs;

    public AdminRequest(String commandJson, long budgetMs) {
        this.commandJson = commandJson;
        this.budgetMs = budgetMs;
    }

    public String getCommandJson() {
        return commandJson;
    }

    public long getBudgetMs() {
        return budgetMs;
    }
}
