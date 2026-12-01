package com.onionsoftware.mk119.commtestsuite.db.bean.error;

import com.onionsoftware.mk119.commtestsuite.enums.ErrorMode;

import lombok.Getter;
import lombok.Setter;

import javax.persistence.*;

/** SIMULATION — 시뮬레이션 값을 에러 값으로 바꾸고 잠근다. DB 장비는 SQL 로 쓴다 */
@Entity
@Table(name = "error_simulation")
@DiscriminatorValue("4")
@PrimaryKeyJoinColumn(name = "error_id")
@Getter
@Setter
public class SimulationError extends ValueError {
    /** 쓸 값 */
    @Column(name = "value", nullable = false)
    private Double value;

    @Override
    public ErrorMode getMode() {
        return ErrorMode.SIMULATION;
    }
}
