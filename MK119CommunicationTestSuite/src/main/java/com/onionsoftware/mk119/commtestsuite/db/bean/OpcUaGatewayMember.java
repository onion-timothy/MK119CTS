package com.onionsoftware.mk119.commtestsuite.db.bean;

import lombok.Getter;
import lombok.Setter;

import javax.persistence.*;

/**
 * OPC UA 게이트웨이의 하위 장비 한 줄(docs/OPC_UA_SIMULATION_DESIGN.md §4.5·§8.2).
 * <p>
 * <b>외래키를 걸지 않는다.</b> 하위 장비를 지워도 이 행은 남고, 게이트웨이가 떠 있는 동안 그 장비의 노드가
 * Bad_ConfigurationError 를 낸다 — 뒤의 장비가 사라진 실제 게이트웨이(Kepware 등)와 같은 장애 시뮬레이션이다.
 * 게이트웨이 자신을 지우면 DeviceService.deleteDevice 가 그 게이트웨이의 행을 지운다.
 * MariaDB·SQL Server 모두 IDENTITY 값을 다시 쓰지 않으므로 남은 행이 나중에 다른 장비를 가리키는 일은 없다.
 */
@Getter
@Setter
@Entity
@Table(name = "opcua_gateway_members",
        uniqueConstraints = @UniqueConstraint(name = "uk_opcua_gateway_member", columnNames = {"gateway_id", "member_id"}))
public class OpcUaGatewayMember {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Integer id;

    @Column(name = "gateway_id", nullable = false)
    private Integer gatewayId;

    @Column(name = "member_id", nullable = false)
    private Integer memberId;

    public OpcUaGatewayMember() {
    }

    public OpcUaGatewayMember(Integer gatewayId, Integer memberId) {
        this.gatewayId = gatewayId;
        this.memberId = memberId;
    }
}
