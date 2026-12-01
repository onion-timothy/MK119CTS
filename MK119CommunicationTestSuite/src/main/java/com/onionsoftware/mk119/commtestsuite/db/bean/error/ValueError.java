package com.onionsoftware.mk119.commtestsuite.db.bean.error;

import com.onionsoftware.mk119.commtestsuite.db.bean.Simulation;
import lombok.Getter;
import lombok.Setter;

import javax.persistence.Column;
import javax.persistence.JoinColumn;
import javax.persistence.ManyToOne;
import javax.persistence.MappedSuperclass;

/**
 * 시뮬레이션 하나의 값을 바꾸는 에러(SIMULATION·STATUS). 값을 ERROR_SIMULATION 으로 쓰고 holdSeconds 동안 잠근다.
 * 잠금이 풀리면 시뮬레이션이 다음 주기에 값을 되돌린다.
 * <p>
 * 테이블을 따로 두지 않는다(@MappedSuperclass). 칸은 모드 테이블마다 들어간다.
 */
@Getter
@Setter
@MappedSuperclass
public abstract class ValueError extends DeviceError {
    @ManyToOne
    @JoinColumn(name = "simulation_id", nullable = false)
    private Simulation simulation;

    /** 쓴 뒤 잠글 시간(초). 예전 errors.simulation_stop */
    @Column(name = "hold_seconds", nullable = false)
    private int holdSeconds;

    /**
     * 쓸 값. 칸은 모드 테이블마다 하위 클래스에 둔다 — SIMULATION 은 NOT NULL, STATUS 는 비울 수 있다(지금 값을 그대로 잠근다).
     * 여기 두고 하위 클래스에서 @AttributeOverride 로 nullable 을 바꾸면 Hibernate 가 무시한다(HHH000499, 엔터티 상속).
     */
    public abstract Double getValue();

    public abstract void setValue(Double value);
}
