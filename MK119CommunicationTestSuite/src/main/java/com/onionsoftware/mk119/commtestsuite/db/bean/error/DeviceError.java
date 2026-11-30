package com.onionsoftware.mk119.commtestsuite.db.bean.error;

import com.onionsoftware.mk119.commtestsuite.db.bean.Device;
import com.onionsoftware.mk119.commtestsuite.enums.ErrorMode;
import lombok.Getter;
import lombok.Setter;

import javax.persistence.*;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 장비에 거는 에러의 공통 속성. 모드마다 하위 클래스가 자기 테이블에 자기 값만 둔다(JOINED).
 * <p>
 * 판별 열은 예전부터 있던 {@code errors.mode} 다. 값은 {@link ErrorMode} 의 순서이고 하위 클래스의
 * {@code @DiscriminatorValue} 와 같아야 한다. 그래서 ErrorMode 는 끝에만 값을 붙인다.
 * 설계: docs/ERROR_SCHEMA_REDESIGN.md
 */
@Getter
@Setter
@Entity
@Table(name = "errors")
@Inheritance(strategy = InheritanceType.JOINED)
@DiscriminatorColumn(name = "mode", discriminatorType = DiscriminatorType.INTEGER)
public abstract class DeviceError {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Integer id;

    @ManyToOne
    @JoinColumn(name = "device_id", nullable = false)
    private Device device;

    /** 판정마다 발동할 확률(%) 0~100 */
    @Column(nullable = false)
    private int frequency;

    /** 확률 판정 주기(초). 이 간격마다 주사위를 굴린다 */
    @Column(name = "`interval`", nullable = false)
    private int interval;

    @Column(nullable = false)
    private int enabled;

    public static final int ERROR_DISABLED = 0;
    public static final int ERROR_ENABLED = 1;

    /** 이 하위 클래스의 모드. 판별 열 값과 같다 */
    public abstract ErrorMode getMode();

    public boolean isErrorEnabled() {
        return enabled == ERROR_ENABLED;
    }

    /**
     * frequency(0~100 percent)를 기반으로 이번 tick에 에러가 발동할지 확률 판정한다.
     * frequency ≤ 0 이면 항상 false, ≥ 100 이면 항상 true.
     */
    public boolean shouldFire() {
        if (frequency <= 0) return false;
        if (frequency >= 100) return true;
        return ThreadLocalRandom.current().nextInt(100) < frequency;
    }

    /** 같은 모드의 빈 에러. 복사·일괄 등록이 쓴다 */
    public static DeviceError newOf(ErrorMode mode) {
        switch (mode) {
            case DISCARD: return new DiscardError();
            case TIMEOUT: return new TimeoutError();
            case GARBAGE: return new GarbageError();
            case DISCONNECT: return new DisconnectError();
            case SIMULATION: return new SimulationError();
            case STATUS: return new StatusError();
            default: throw new IllegalArgumentException("Unknown error mode " + mode);
        }
    }
}
