package com.onionsoftware.mk119.commtestsuite.db.repository;

import com.onionsoftware.mk119.commtestsuite.db.bean.OpcUaGatewayMember;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

public interface OpcUaGatewayMemberRepository extends JpaRepository<OpcUaGatewayMember, Integer> {
    List<OpcUaGatewayMember> findByGatewayIdOrderByIdAsc(Integer gatewayId);

    List<OpcUaGatewayMember> findByMemberId(Integer memberId);

    @Transactional
    @Modifying
    void deleteByGatewayId(Integer gatewayId);
}
