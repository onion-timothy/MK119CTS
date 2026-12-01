package com.onionsoftware.mk119.commtestsuite.db.bean;

import com.onionsoftware.mk119.commtestsuite.db.bean.converter.JsonStringPolicyListConverter;
import lombok.Getter;
import lombok.Setter;
import org.springframework.stereotype.Component;

import javax.persistence.*;
import java.util.List;

@Getter
@Setter
@Component
@Entity
@Table(name = "simulations", uniqueConstraints = {@UniqueConstraint(columnNames = {"name", "device_id"})})
public class Simulation implements Cloneable {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Integer id;
    @ManyToOne
    @JoinColumn(name = "device_id")
    Device device;
    @Lob
    private String target;
    @Convert(converter = JsonStringPolicyListConverter.class)
    @Lob
    private List<SimulationPolicy> policies;
    @Column(name="`interval`")
    private int interval;
    private int enabled;
    String name;
    /**
     * 제어 수용 시 시뮬레이션 정지 동작.
     * 0: 정지 없음.
     * N > 0: N초 동안 해당 target 을 쓰기 보호한다 (ServerData lock. 재시작 시 초기화).
     * N < 0: 영구 정지 (DB에 enabled=DISABLED 기록).
     */
    int stopOnControl;
    /**
     * OPC UA 노드의 읽기 전용(docs/OPC_UA_SIMULATION_DESIGN.md §8.1). 1 이면 클라이언트 Write 를 Bad_NotWritable 로 거절한다.
     * 사람 쪽 쓰기(편집기·REST·Test Plan)와 시뮬레이션은 막지 않는다. OPC_UA 가 아닌 장비는 늘 0 이다.
     * 옛 행은 NULL 이고 0 으로 본다.
     */
    @Column(name = "read_only")
    private Integer readOnly;

    /** 클라이언트 쓰기를 막는 노드인지. NULL 은 0 으로 본다 */
    public boolean readOnlyNode() {
        return readOnly != null && readOnly == 1;
    }

    public static final int ENABLED = 1;
    public static final int DISABLED = 0;

    @Override
    public Simulation clone() {
        try {
            Simulation clone = (Simulation) super.clone();
            clone.id = null;
            clone.device = this.device;
            clone.target = this.target;
            clone.policies = this.policies;
            clone.interval = this.interval;
            clone.enabled = this.enabled;
            clone.stopOnControl = this.stopOnControl;
            clone.readOnly = this.readOnly;
            return clone;
        } catch (CloneNotSupportedException e) {
            throw new AssertionError();
        }
    }
}
