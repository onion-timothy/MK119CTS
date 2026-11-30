package com.onionsoftware.mk119.commtestsuite.enums;

/**
 * 에러 모드. 순서가 곧 DB 코드다(errors.mode, 각 에러 엔터티의 @DiscriminatorValue).
 * 순서를 바꾸거나 중간에 끼우지 않는다. 새 모드는 끝에 붙인다.
 */
public enum ErrorMode {
    DISCARD(0),
    TIMEOUT(1),
    GARBAGE(2),
    DISCONNECT(3),
    SIMULATION(4),
    /** SIMULATION + OPC UA 노드 품질. OPC UA 장비만 */
    STATUS(5);

    final private int value;

    ErrorMode(int value) {
        this.value = value;
    }

    public int value() {
        return this.value;
    }

    /** 응답을 망가뜨리는 모드(장비 서버에 걸리는 System Error) */
    public boolean isSystem() {
        return this == DISCARD || this == TIMEOUT || this == GARBAGE || this == DISCONNECT;
    }

    /** 시뮬레이션 값을 바꾸는 모드 */
    public boolean isValue() {
        return this == SIMULATION || this == STATUS;
    }
}
