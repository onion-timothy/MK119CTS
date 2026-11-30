package com.onionsoftware.mk119.commtestsuite.web;

import com.onionsoftware.mk119.commtestsuite.db.bean.Device;
import com.onionsoftware.mk119.commtestsuite.db.bean.Simulation;
import com.onionsoftware.mk119.commtestsuite.db.bean.error.StatusError;
import com.onionsoftware.mk119.commtestsuite.db.bean.error.TimeoutError;
import com.onionsoftware.mk119.commtestsuite.db.service.ErrorService;
import com.onionsoftware.mk119.commtestsuite.enums.OpcUaStatus;
import com.onionsoftware.mk119.commtestsuite.web.bean.ErrorForm;
import com.onionsoftware.mk119.commtestsuite.web.bean.ErrorView;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** REST 본문 ↔ 폼, 엔터티 → 화면 모양. 설계: docs/ERROR_SCHEMA_REDESIGN.md §6.2 */
class ErrorMappingTest {

    @Test
    void unknownFieldIsRejected() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("mode", "DISCARD");
        body.put("errorDuration", 3);   // 옛 이름
        ErrorService.InvalidErrorException e = assertThrows(ErrorService.InvalidErrorException.class,
                () -> ErrorController.formOf(body));
        assertEquals("Unknown field \"errorDuration\".", e.getMessage());
    }

    @Test
    void oldExcelColumnIsUnknown() {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("mode", "TIMEOUT");
        row.put("timeout", 1);
        assertEquals("timeout", ErrorForm.unknownColumn(row));
    }

    @Test
    void statusCodeNameBecomesItsCode() {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("statusCode", "Bad_SensorFailure");
        assertEquals((double) OpcUaStatus.Bad_SensorFailure.code, ErrorForm.fromRow(row).getStatusCode());
    }

    @Test
    void viewHasOnlyTheFieldsOfItsMode() {
        Device d = new Device();
        d.setId(3);
        TimeoutError t = new TimeoutError();
        t.setId(7);
        t.setDevice(d);
        t.setDurationSeconds(8);
        t.setDelaySeconds(3);
        ErrorView v = ErrorView.of(t);
        assertEquals("TIMEOUT", v.getMode());
        assertEquals(8, v.getDurationSeconds());
        assertEquals(3, v.getDelaySeconds());
        assertNull(v.getLength());
        assertNull(v.getSimulationId());
        assertNull(v.getHoldSeconds());

        Simulation s = new Simulation();
        s.setId(12);
        s.setName("Boiler temp");
        s.setTarget("3_100");
        StatusError st = new StatusError();
        st.setDevice(d);
        st.setSimulation(s);
        st.setHoldSeconds(10);
        st.setStatusCode(OpcUaStatus.Uncertain_LastUsableValue.code);
        ErrorView sv = ErrorView.of(st);
        assertEquals("Boiler temp", sv.getSimulationName());
        assertNull(sv.getValue(), "값을 비운 STATUS 는 value 가 없다");
        assertEquals("Uncertain_LastUsableValue", sv.getStatusName());
        assertNull(sv.getDurationSeconds());
    }
}
