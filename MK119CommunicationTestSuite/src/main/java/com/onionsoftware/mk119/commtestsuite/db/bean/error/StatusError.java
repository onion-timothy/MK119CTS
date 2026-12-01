package com.onionsoftware.mk119.commtestsuite.db.bean.error;

import com.onionsoftware.mk119.commtestsuite.enums.ErrorMode;
import lombok.Getter;
import lombok.Setter;

import javax.persistence.*;

/**
 * STATUS — SIMULATION 에 노드 품질(OPC UA StatusCode)을 더한 것. OPC UA 장비만 쓴다.
 * 값을 쓰고(value 가 비면 지금 값 그대로) holdSeconds 동안 잠그며, 그동안 노드가 statusCode 를 낸다.
 * 설계: docs/OPC_UA_SIMULATION_DESIGN.md §7.4
 */
@Getter
@Setter
@Entity
@Table(name = "error_status")
@DiscriminatorValue("5")
@PrimaryKeyJoinColumn(name = "error_id")
public class StatusError extends ValueError {
    /** 쓸 값. 비면 지금 값을 그대로 잠근다 */
    @Column(name = "value")
    private Double value;

    /** OPC UA StatusCode(UInt32). 고를 수 있는 값은 {@link com.onionsoftware.mk119.commtestsuite.enums.OpcUaStatus} */
    @Column(name = "status_code", nullable = false)
    private long statusCode;

    @Override
    public ErrorMode getMode() {
        return ErrorMode.STATUS;
    }
}
