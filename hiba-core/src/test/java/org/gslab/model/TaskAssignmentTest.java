package org.gslab.model;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class TaskAssignmentTest {

    @Test
    @DisplayName("fromMap 保留服務自己的欄位，toMap 原樣帶回；授權憑證與發起憑據不帶進執行器")
    void keepsServiceFields() {
        Map<String, Object> m = new HashMap<>();
        m.put("requestName", "r1");
        m.put("serviceName", "getData");
        m.put("nodeName", "NewNode-12");
        m.put("tier", 2);
        m.put("fileName", "x.csv");
        m.put("roadType", List.of("roadIntersection"));
        m.put("source", "scada");
        m.put("path", "/api/view/machines");
        m.put("authorization", Map.of("sigs", List.of()));
        m.put("initiator", Map.of("id", "x"));

        Map<String, Object> back = TaskAssignment.fromMap(m).toMap();
        assertThat(back)
                .containsEntry("source", "scada")
                .containsEntry("path", "/api/view/machines")
                .containsEntry("requestName", "r1")
                .containsEntry("serviceName", "getData")
                .containsEntry("nodeName", "NewNode-12")
                .containsEntry("tier", 2)
                .containsEntry("fileName", "x.csv")
                .containsEntry("roadType", List.of("roadIntersection"))
                .doesNotContainKeys("authorization", "initiator");
    }
}
