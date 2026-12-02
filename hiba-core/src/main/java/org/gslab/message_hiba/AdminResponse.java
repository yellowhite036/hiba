package org.gslab.message_hiba;

import java.util.ArrayList;
import java.util.List;

/** 管理指令的結果：這個節點與它轉送的節點的結果（每台一個 JSON） */
public class AdminResponse extends Message {

    private static final long serialVersionUID = 1L;

    private final String commandId;
    private final ArrayList<String> results;
    private final ArrayList<String> notes;

    public AdminResponse(String commandId, List<String> results, List<String> notes) {
        this.commandId = commandId;
        this.results = new ArrayList<>(results);
        this.notes = new ArrayList<>(notes);
    }

    public String getCommandId() {
        return commandId;
    }

    public List<String> getResults() {
        return results;
    }

    public List<String> getNotes() {
        return notes;
    }
}
