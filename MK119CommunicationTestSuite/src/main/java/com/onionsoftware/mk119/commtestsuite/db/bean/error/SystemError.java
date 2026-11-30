package com.onionsoftware.mk119.commtestsuite.db.bean.error;

import lombok.Getter;
import lombok.Setter;

import javax.persistence.Column;
import javax.persistence.MappedSuperclass;

/**
 * 응답 자체를 망가뜨리는 에러(DISCARD·TIMEOUT·GARBAGE·DISCONNECT). 장비 서버에 걸리고 장비당 하나만 활성이다.
 * <p>
 * 테이블을 따로 두지 않는다(@MappedSuperclass). duration_seconds 는 모드 테이블마다 들어간다.
 */
@Getter
@Setter
@MappedSuperclass
public abstract class SystemError extends DeviceError {
    /** 발동하면 유지하는 시간(초) 1~300 */
    @Column(name = "duration_seconds", nullable = false)
    private int durationSeconds;
}
