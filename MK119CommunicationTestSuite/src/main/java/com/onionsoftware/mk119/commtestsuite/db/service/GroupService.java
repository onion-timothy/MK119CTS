package com.onionsoftware.mk119.commtestsuite.db.service;

import com.onionsoftware.mk119.commtestsuite.db.bean.Group;
import com.onionsoftware.mk119.commtestsuite.db.repository.GroupRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
@RequiredArgsConstructor
public class GroupService {
    private final GroupRepository groupRepository;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private com.onionsoftware.mk119.commtestsuite.io.opcua.OpcUaRuntime opcUaRuntime;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private com.onionsoftware.mk119.commtestsuite.db.repository.DeviceRepository deviceRepository;

    public void makeRootGroup(){
        if(groupRepository.count() == 0){
            Group root = new Group();
            root.setParentId(0);
            root.setName("ROOT");
            groupRepository.save(root);
        }
    }

    public List<Group> selectGroups() {
        return groupRepository.findAll();
    }

    public List<Group> selectGroupsByParentGroupId(Integer parent_id) {
        return groupRepository.findGroupsByParentId(parent_id);
    }

    /**
     * 같은 부모 아래에 이미 이 이름(대소문자 무시)이 있는가. 이름을 바꿀 때는 저장된 행의 부모를 기준으로 하고 자신은 뺀다.
     * 최종 판정은 DB 의 UNIQUE 제약(uk_groups_parent_name)이 한다. 이 검사는 흔한 실수에 제약 위반 ERROR 로그가 남지 않게 미리 거른다.
     */
    public boolean siblingNameTaken(Group group) {
        if (group == null || group.getName() == null) return false;
        Integer parentId = group.getParentId();
        if (group.getId() != null) {
            Group stored = groupRepository.findById(group.getId()).orElse(null);
            if (stored != null) parentId = stored.getParentId();
        }
        if (parentId == null) return false;
        for (Group g : groupRepository.findGroupsByParentId(parentId)) {
            if (g.getId().equals(group.getId())) continue;
            if (g.getName() != null && g.getName().trim().equalsIgnoreCase(group.getName().trim())) return true;
        }
        return false;
    }

    public void insertGroup(Group group) {
        groupRepository.save(group);
    }

    public void deleteGroup(Integer id) {
        // 장비는 JPA cascade 로 함께 지워진다. 게이트웨이의 그 장비 노드가 Bad_ConfigurationError 를 내도록 먼저 알린다(OPC UA 설계 §8.2)
        // 장비 목록은 지연 로딩이라 트랜잭션 밖에서 만지면 실패한다. 그룹 id 로 따로 찾는다. 알리지 못해도 삭제는 막지 않는다
        if (opcUaRuntime != null && deviceRepository != null) {
            try {
                deviceRepository.findDevicesByGroupId(id).forEach(d -> AfterCommit.run(() -> opcUaRuntime.onDeviceDeleted(d.getId())));
            } catch (RuntimeException e) {
                org.slf4j.LoggerFactory.getLogger("agent").warn("Could not tell OPC UA gateways about devices of group {}.", id, e);
            }
        }
        groupRepository.deleteById(id);
    }

    /**
     * 이름만 바꾼다. 화면은 {id, name} 만 보내오므로 받은 객체를 그대로 저장하면
     * parentId 가 null 로 덮여 트리 계층이 끊긴다. 저장된 행을 읽어 이름만 올린다.
     */
    public void renameGroup(Group group) {
        if (group == null || group.getId() == null) return;
        Group stored = groupRepository.findById(group.getId()).orElse(null);
        if (stored == null) return;
        stored.setName(group.getName());
        groupRepository.save(stored);
    }
}
