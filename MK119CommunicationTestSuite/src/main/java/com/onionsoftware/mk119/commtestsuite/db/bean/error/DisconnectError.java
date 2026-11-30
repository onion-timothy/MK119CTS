package com.onionsoftware.mk119.commtestsuite.db.bean.error;

import com.onionsoftware.mk119.commtestsuite.enums.ErrorMode;

import javax.persistence.DiscriminatorValue;
import javax.persistence.Entity;
import javax.persistence.PrimaryKeyJoinColumn;
import javax.persistence.Table;

/** DISCONNECT — 포트를 내리고 연결을 끊는다. 모드만의 값은 없다 */
@Entity
@Table(name = "error_disconnect")
@DiscriminatorValue("3")
@PrimaryKeyJoinColumn(name = "error_id")
public class DisconnectError extends SystemError {
    @Override
    public ErrorMode getMode() {
        return ErrorMode.DISCONNECT;
    }
}
