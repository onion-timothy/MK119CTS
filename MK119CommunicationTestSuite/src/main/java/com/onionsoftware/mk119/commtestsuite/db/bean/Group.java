package com.onionsoftware.mk119.commtestsuite.db.bean;

import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.Getter;
import lombok.Setter;

import javax.persistence.*;
import java.util.List;

@Getter
@Setter
@Entity
/*
 * 같은 부모 그룹 바로 아래에서는 이름이 겹치지 않는다. 대소문자 비교는 DB 콜레이션(두 DB 모두 CI)에 맡긴다.
 * 기존 DB 에는 ddl-auto=update 가 기동 때 이 제약을 건다(Hibernate 기본 DROP_RECREATE_QUIETLY).
 * 이미 겹친 이름이 있으면 조용히 걸리지 않는다 — docs/BULK_ATOMICITY_PLAN.md §1.4
 */
@Table(name = "groups",
        uniqueConstraints = @UniqueConstraint(name = "uk_groups_parent_name", columnNames = {"parent_id", "name"}))
public class Group {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Integer id;
    // 유일 제약이 열 이름으로 찾으므로 물리 이름을 적어 둔다(적지 않으면 논리 이름 parentId 로 찾아 기동이 실패한다)
    @Column(name = "parent_id")
    private Integer parentId;
    @Column(name = "name")
    private String name;

    @OneToMany(mappedBy = "group", cascade = CascadeType.REMOVE)
    @JsonIgnore
    private List<Device> devices;
}
