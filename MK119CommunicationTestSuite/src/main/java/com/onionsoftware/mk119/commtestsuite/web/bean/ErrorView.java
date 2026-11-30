package com.onionsoftware.mk119.commtestsuite.web.bean;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.onionsoftware.mk119.commtestsuite.db.bean.Simulation;
import com.onionsoftware.mk119.commtestsuite.db.bean.error.*;
import com.onionsoftware.mk119.commtestsuite.enums.OpcUaStatus;
import lombok.Getter;

/**
 * 화면·REST 로 내보내는 에러 하나. 그 모드의 칸만 나타난다(나머지는 JSON 에서 빠진다).
 * 설계: docs/ERROR_SCHEMA_REDESIGN.md §6.2
 */
@Getter
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ErrorView {
    private Integer id;
    private Integer deviceId;
    private String mode;
    private int frequency;
    private int interval;
    private int enabled;
    private Integer durationSeconds;
    private Integer delaySeconds;
    private Integer length;
    private Integer simulationId;
    private String simulationName;
    private String target;
    private Double value;
    private Integer holdSeconds;
    private Long statusCode;
    private String statusName;

    public static ErrorView of(DeviceError e) {
        ErrorView v = new ErrorView();
        v.id = e.getId();
        v.deviceId = e.getDevice() == null ? null : e.getDevice().getId();
        v.mode = e.getMode().name();
        v.frequency = e.getFrequency();
        v.interval = e.getInterval();
        v.enabled = e.getEnabled();
        if (e instanceof SystemError) v.durationSeconds = ((SystemError) e).getDurationSeconds();
        if (e instanceof TimeoutError) v.delaySeconds = ((TimeoutError) e).getDelaySeconds();
        if (e instanceof GarbageError) v.length = ((GarbageError) e).getLength();
        if (e instanceof ValueError) {
            ValueError ve = (ValueError) e;
            Simulation s = ve.getSimulation();
            if (s != null) {
                v.simulationId = s.getId();
                v.simulationName = s.getName();
                v.target = s.getTarget();
            }
            v.value = ve.getValue();
            v.holdSeconds = ve.getHoldSeconds();
        }
        if (e instanceof StatusError) {
            v.statusCode = ((StatusError) e).getStatusCode();
            OpcUaStatus named = OpcUaStatus.ofCode(v.statusCode);
            v.statusName = named == null ? null : named.name();
        }
        return v;
    }
}
