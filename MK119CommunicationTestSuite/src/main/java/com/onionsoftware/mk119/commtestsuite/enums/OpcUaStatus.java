package com.onionsoftware.mk119.commtestsuite.enums;

/**
 * STATUS 에러가 걸 수 있는 OPC UA StatusCode. 값은 OPC Foundation StatusCode.csv(Milo StatusCodes 와 같음).
 * 화면 목록과 검사가 이 표를 쓴다 — cts-error-rules.js 의 STATUS_CODES 와 같게 둔다.
 */
public enum OpcUaStatus {
    Good(0x00000000L),
    Uncertain_LastUsableValue(0x40900000L),
    Uncertain_NoCommunicationLastUsableValue(0x408F0000L),
    Uncertain_SensorNotAccurate(0x40930000L),
    Uncertain_EngineeringUnitsExceeded(0x40940000L),
    Uncertain_SubstituteValue(0x40910000L),
    Bad_SensorFailure(0x808C0000L),
    Bad_DeviceFailure(0x808B0000L),
    Bad_CommunicationError(0x80050000L),
    Bad_NoCommunication(0x80310000L),
    Bad_OutOfService(0x808D0000L),
    Bad_WaitingForInitialData(0x80320000L),
    Bad_ConfigurationError(0x80890000L);

    public final long code;

    OpcUaStatus(long code) {
        this.code = code;
    }

    /** 코드로 찾는다. 없으면 null */
    public static OpcUaStatus ofCode(long code) {
        for (OpcUaStatus s : values()) if (s.code == code) return s;
        return null;
    }
}
