package com.onionsoftware.mk119.commtestsuite.db.bean.error;

import com.onionsoftware.mk119.commtestsuite.enums.ErrorMode;
import lombok.Getter;
import lombok.Setter;

import javax.persistence.*;

/** GARBAGE — 응답 대신 무작위 바이트를 보낸다 */
@Getter
@Setter
@Entity
@Table(name = "error_garbage")
@DiscriminatorValue("2")
@PrimaryKeyJoinColumn(name = "error_id")
public class GarbageError extends SystemError {
    /** 무작위 바이트 수 1~1024. 예전 errors.garbage_length */
    @Column(name = "length", nullable = false)
    private int length;

    @Override
    public ErrorMode getMode() {
        return ErrorMode.GARBAGE;
    }
}
