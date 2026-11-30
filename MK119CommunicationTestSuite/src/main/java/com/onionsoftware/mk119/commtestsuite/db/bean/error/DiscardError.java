package com.onionsoftware.mk119.commtestsuite.db.bean.error;

import com.onionsoftware.mk119.commtestsuite.enums.ErrorMode;

import javax.persistence.DiscriminatorValue;
import javax.persistence.Entity;
import javax.persistence.PrimaryKeyJoinColumn;
import javax.persistence.Table;

/** DISCARD — 응답을 보내지 않는다. 모드만의 값은 없다 */
@Entity
@Table(name = "error_discard")
@DiscriminatorValue("0")
@PrimaryKeyJoinColumn(name = "error_id")
public class DiscardError extends SystemError {
    @Override
    public ErrorMode getMode() {
        return ErrorMode.DISCARD;
    }
}
