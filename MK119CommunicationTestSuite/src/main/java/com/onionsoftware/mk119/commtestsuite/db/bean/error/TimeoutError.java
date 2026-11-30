package com.onionsoftware.mk119.commtestsuite.db.bean.error;

import com.onionsoftware.mk119.commtestsuite.enums.ErrorMode;
import lombok.Getter;
import lombok.Setter;

import javax.persistence.*;

/** TIMEOUT — 응답을 늦게 보낸다 */
@Getter
@Setter
@Entity
@Table(name = "error_timeout")
@DiscriminatorValue("1")
@PrimaryKeyJoinColumn(name = "error_id")
public class TimeoutError extends SystemError {
    /** 응답을 늦출 시간(초) 0~10. 예전 errors.timeout */
    @Column(name = "delay_seconds", nullable = false)
    private int delaySeconds;

    @Override
    public ErrorMode getMode() {
        return ErrorMode.TIMEOUT;
    }
}
