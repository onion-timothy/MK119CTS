package com.onionsoftware.mk119.commtestsuite.web;

import com.onionsoftware.mk119.commtestsuite.db.bean.*;
import com.onionsoftware.mk119.commtestsuite.db.service.DeviceService;
import com.onionsoftware.mk119.commtestsuite.db.service.AllOrNothing;
import com.onionsoftware.mk119.commtestsuite.db.service.BatchRefusedException;
import com.onionsoftware.mk119.commtestsuite.db.service.DeviceSettingsValidator;
import com.onionsoftware.mk119.commtestsuite.db.service.ErrorService;
import com.onionsoftware.mk119.commtestsuite.db.bean.error.DeviceError;
import com.onionsoftware.mk119.commtestsuite.db.service.GroupService;
import com.onionsoftware.mk119.commtestsuite.db.service.SimulationService;
import com.onionsoftware.mk119.commtestsuite.db.service.SimulationTargetValidator;
import com.onionsoftware.mk119.commtestsuite.enums.Policy;
import com.onionsoftware.mk119.commtestsuite.enums.Protocol;
import com.onionsoftware.mk119.commtestsuite.enums.Transport;
import com.google.gson.Gson;
import com.onionsoftware.mk119.commtestsuite.io.bacnet.tag.BACnetObjectIdentifier;
import com.onionsoftware.mk119.commtestsuite.io.netty.IOServer;
import com.onionsoftware.mk119.commtestsuite.io.netty.serverData.EthernetIPTypes;
import com.onionsoftware.mk119.commtestsuite.io.netty.IOServerInstances;
import com.onionsoftware.mk119.commtestsuite.io.netty.decoder.MkDecoderInterface;
import com.onionsoftware.mk119.commtestsuite.io.netty.handler.MkHandler;
import com.onionsoftware.mk119.commtestsuite.enums.DataType;
import com.onionsoftware.mk119.commtestsuite.web.bean.ServerDataSnapshot;
import com.onionsoftware.mk119.commtestsuite.web.bean.ServerDataWriteRequest;
import com.onionsoftware.mk119.commtestsuite.web.bean.Session;
import com.onionsoftware.mk119.commtestsuite.web.dto.SimulationListItem;
import com.onionsoftware.mk119.commtestsuite.web.serverdata.ServerDataWriteService;
import io.netty.channel.ChannelInboundHandlerAdapter;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import javax.persistence.EntityNotFoundException;
import java.net.InetSocketAddress;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

@RestController
@RequestMapping(value = "/api")
@RequiredArgsConstructor
public class ApiController {
    private final DeviceService deviceService;
    private final GroupService groupService;
    private final SimulationService simulationService;
    private final IOServerInstances ioServerInstances;
    private final ServerDataWriteService serverDataWriteService;
    private final SimulationTargetValidator simulationTargetValidator;
    private final AllOrNothing allOrNothing;
    private final ErrorService errorService;
    private final Logger logger = LoggerFactory.getLogger("api");

    @RequestMapping(value = "/device/devices/{group_id}", method = RequestMethod.GET)
    public List<Device> getDevicesByGroupId(@PathVariable Integer group_id) {
        return deviceService.selectDevicesByGroupId(group_id);
    }

    @RequestMapping(value = "/device/devices/treeData", method = RequestMethod.GET)
    public List<Map<?, ?>> getDevicesTreeData(@RequestParam Integer id) {
        List<Group> groups = new ArrayList<>(groupService.selectGroupsByParentGroupId(id));
        List<Device> devices = new ArrayList<>(deviceService.selectDevicesByGroupId(id));

        Comparator<String> nameCmp = Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER);
        groups.sort(Comparator.comparing((Group g) -> g.getName(), nameCmp));
        devices.sort(Comparator.comparing((Device d) -> d.getName(), nameCmp));

        List<Map<?, ?>> ret = new LinkedList<>();
        for (Group group : groups) {
            Map<Object, Object> groupObj = new HashMap<>();
            groupObj.put("id", "g_" + group.getId());
            // parentId 가 비어 있는 행도 트리 전체를 깨뜨리지 않도록 최상위로 올린다.
            Integer parentId = group.getParentId();
            groupObj.put("parent", parentId == null || parentId == 0 ? "#" : "g_" + parentId);
            groupObj.put("text", group.getName());
            groupObj.put("children", true);
            groupObj.put("type", "group");
            // 트리가 그룹 옆에 식구 수를 적는다. 펼치기 전에도 보여야 해서 여기서 세어 보낸다
            groupObj.put("count", groupService.selectGroupsByParentGroupId(group.getId()).size()
                    + deviceService.selectDevicesByGroupId(group.getId()).size());
            ret.add(groupObj);
        }

        for (Device device : devices) {
            Map<Object, Object> deviceObj = new HashMap<>();
            deviceObj.put("id", "d_" + device.getId());
            deviceObj.put("parent", device.getGroup().getId() == 0 ? "#" : "g_" + device.getGroup().getId());
            deviceObj.put("text", device.getName());
            deviceObj.put("children", false);
            deviceObj.put("type", "device");
            // 트리가 장비 옆에 프로토콜 배지를 단다
            deviceObj.put("protocol", device.getProtocol() == null ? null : device.getProtocol().name());
            ret.add(deviceObj);
        }
        return ret;
    }

    @RequestMapping(value = "/group/groups/treeData", method = RequestMethod.GET)
    public List<Map<?, ?>> getGroupsTreeData() {
        List<Group> groups = groupService.selectGroups();

        List<Map<?, ?>> ret = new LinkedList<>();
        for (Group group : groups) {
            Map<Object, Object> groupObj = new HashMap<>();
            groupObj.put("id", "g_" + group.getId());
            // parentId 가 비어 있는 행도 트리 전체를 깨뜨리지 않도록 최상위로 올린다.
            Integer parentId = group.getParentId();
            groupObj.put("parent", parentId == null || parentId == 0 ? "#" : "g_" + parentId);
            groupObj.put("text", group.getName());
            groupObj.put("type", "group");
            ret.add(groupObj);
        }
        return ret;
    }

    @RequestMapping(value = "/device/{id}")
    public Device getDevice(@PathVariable Integer id) {
        return deviceService.selectDevice(id);
    }

    /** 초기 화면 로드용 ServerData 스냅샷. WS 접속과 별개로 REST 로도 조회 가능. */
    @RequestMapping(value = "/devices/{device_id}/serverdata", method = RequestMethod.GET)
    public ResponseEntity<ServerDataSnapshot> getServerDataSnapshot(@PathVariable Integer device_id) {
        return ioServerInstances.getServerInstance(device_id)
                .filter(s -> s.getServerData() != null)
                .map(s -> ResponseEntity.ok(ServerDataSnapshot.of(0L, s.getServerData())))
                .orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND).build());
    }

    /**
     * ServerData 쓰기 (REST). Server Data 화면과 서드파티/스크립트/CI 가 쓴다.
     * 검증과 쓰기는 {@link ServerDataWriteService} 가 하고(Test Plan 과 같은 경로),
     * 여기서는 그 결과를 그대로 응답한다. {@code API_WRITE} 소스로 처리되며,
     * {@code ServerDataBridge} 를 통해 접속중인 WS 구독자에게도 자동 브로드캐스트된다.
     */
    @RequestMapping(value = "/devices/{device_id}/serverdata", method = RequestMethod.POST)
    public ResponseEntity<Map<String, Object>> writeServerData(
            @PathVariable Integer device_id,
            @RequestBody ServerDataWriteRequest req) {
        ServerDataWriteService.Result result = req == null
                ? serverDataWriteService.write(device_id, null, 0, null, null)
                : serverDataWriteService.write(device_id, req.getTarget(), req.getValue(),
                        req.getDataType(), req.getLockSeconds());
        return ResponseEntity.status(result.getStatus()).body(result.getBody());
    }

    @RequestMapping(value = "/group/addGroup", method = RequestMethod.PUT)
    public ResponseEntity<?> addGroup(@RequestBody Group group) {
        String error = groupNameError(group);
        if (error != null) return ResponseEntity.badRequest().body(error);
        try {
            groupService.insertGroup(group);
        } catch (DataIntegrityViolationException e) {
            return ResponseEntity.badRequest().body(duplicateGroupMessage(group.getName()));
        }
        return ResponseEntity.ok(group);
    }

    /**
     * 같은 부모 아래 이름이 겹칠 때의 문구. 겹침은 DB 의 UNIQUE 제약(uk_groups_parent_name)이 판정한다 —
     * 대소문자만 다른 이름도 두 DB 콜레이션이 같다고 본다.
     */
    private static String duplicateGroupMessage(String name) {
        return "Group name \"" + name + "\" is already used in this group.";
    }

    /** 그룹 이름은 비울 수 없다. 앞뒤 공백은 떼어 저장한다. 예전에는 이름 바꾸기 창을 취소하면 null 이 저장됐다 */
    private String groupNameError(Group group) {
        if (group == null || group.getName() == null || group.getName().trim().isEmpty()) return "Group name cannot be empty.";
        group.setName(group.getName().trim());
        if (groupService.siblingNameTaken(group)) return duplicateGroupMessage(group.getName());
        return null;
    }

    /**
     * 그룹과 그 아래 하위 그룹·장비 전부를 한 트랜잭션으로 지운다. 도중에 실패하면 아무것도 지우지 않는다.
     * 예전에는 장비마다 따로 트랜잭션이라 중간에 실패하면 일부만 지워졌다. docs/BULK_ATOMICITY_PLAN.md §3 B7
     */
    @RequestMapping(value = "/group/deleteGroup/{id}", method = RequestMethod.DELETE)
    public Integer deleteGroup(@PathVariable Integer id) {
        if (id != null && id == 1) throw new BatchRefusedException("ROOT cannot be deleted.");
        allOrNothing.run(() -> deleteGroupTree(id));
        return id;
    }

    /** 하위 그룹부터(깊은 쪽부터) 지운다. 장비를 먼저 지워야 Simulation·Error·Test Plan Action 이 함께 정리된다 */
    private void deleteGroupTree(int groupId) {
        for (Group child : groupService.selectGroupsByParentGroupId(groupId)) deleteGroupTree(child.getId());
        for (Device device : deviceService.selectDevicesByGroupId(groupId)) deviceService.deleteDevice(device.getId());
        groupService.deleteGroup(groupId);
    }

    @RequestMapping(value = "/group/renameGroup", method = RequestMethod.POST)
    public ResponseEntity<?> renameGroup(@RequestBody Group group) {
        String error = groupNameError(group);
        if (error != null) return ResponseEntity.badRequest().body(error);
        try {
            groupService.renameGroup(group);
        } catch (DataIntegrityViolationException e) {
            return ResponseEntity.badRequest().body(duplicateGroupMessage(group.getName()));
        }
        return ResponseEntity.ok(group);
    }

    /**
     * 장비 하나를 만든다. deployFrom 을 주면(Devices 화면의 Deploy to new) 원본 장비의 Simulation 과 Error 전부를
     * 새 장비에 함께 만든다 — 장비·Simulation·Error 를 한 트랜잭션으로 넣고, 하나라도 걸리면 장비도 만들지 않는다.
     */
    @RequestMapping(value = "/device/addDevice", method = RequestMethod.PUT)
    public ResponseEntity<?> addDevice(@RequestBody Device device,
                                       @RequestParam(value = "deployFrom", required = false) Integer deployFrom) {
        String error = nameError(device);
        if (error == null) error = endpointError(device);
        if (error == null) error = commSettingsError(device);
        if (error == null) error = memberError(device);
        if (error != null) return ResponseEntity.badRequest().body(error);
        if (deployFrom != null) return ResponseEntity.ok(addDeviceDeployingFrom(device, deviceOf(deployFrom)));
        try {
            deviceService.insertDevice(device);
        } catch (DataIntegrityViolationException e) {
            return ResponseEntity.badRequest().body(duplicateNameMessage(device.getName()));
        }
        return ResponseEntity.ok(device);
    }

    /** Deploy to new: 장비 → 원본의 Simulation 전부 → Error 전부(값 에러가 이름으로 Simulation 을 찾으므로 이 순서) */
    private Device addDeviceDeployingFrom(Device device, Device source) {
        if (device.getProtocol() != source.getProtocol()) {
            throw new BatchRefusedException("Simulations and errors can be deployed only to a device of the same protocol.");
        }
        List<Simulation> sims = simulationService.selectSimulationsByDeviceId(source.getId());
        List<Integer> errorIds = errorService.selectErrorsByDeviceId(source.getId()).stream()
                .map(DeviceError::getId).collect(Collectors.toList());
        return allOrNothing.run(() -> {
            deviceService.insertDevice(device);
            BatchRefusedException.throwIfAny(deployProblems(source, sims, device));
            deploySimulationsTo(sims, device);
            if (!errorIds.isEmpty()) errorService.deploy(errorIds, Collections.singletonList(device.getId()));
            return device;
        });
    }

    /**
     * 장비 이름: 비지 않고 다른 장비와 겹치지 않는다. 편집기(device_editor.html 의 nameOwner)와 같은 규칙·문구다.
     * 예전에는 DB 의 UNIQUE 제약에만 맡겨 500 과 ERROR 로그가 났다.
     */
    private String nameError(Device device) {
        String name = device.getName();
        if (name == null || name.trim().isEmpty()) return "Name cannot be empty.";
        for (Device d : deviceService.selectDevices()) {
            if (name.equals(d.getName()) && !d.getId().equals(device.getId())) return duplicateNameMessage(name);
        }
        return null;
    }

    /**
     * Transport×Protocol 조합과 엔드포인트(host·transport·port) 겹침. 일괄 등록(validateDeviceRow)과 같은 판정이고,
     * 편집기(device_editor.html 의 clashes)도 같은 규칙으로 저장을 막는다. 예전에는 단건 REST 가 이 검사를 하지 않아
     * 편집기를 거치지 않으면 같은 포트의 장비가 저장됐다. 자기 자신과 DB 장비(바인딩 없음)는 뺀다.
     */
    private String endpointError(Device device) {
        if (device.getTransport() == null) return "Invalid transport.";
        if (device.getProtocol() == null) return "Invalid protocol.";
        String transport = device.getTransport().name(), protocol = device.getProtocol().name();
        Set<String> allowedForTransport = TRANSPORT_PROTOCOLS.get(transport);
        if (allowedForTransport != null && !allowedForTransport.contains(protocol)) {
            return protocol + " is not supported over " + transport + ".";
        }
        if (!bindsEndpoint(protocol)) return null;
        String host = device.getHost();
        if (host == null || host.trim().isEmpty()) return "Missing host.";
        Integer port = device.getPort();
        if (port == null) return "Invalid port.";
        if (port < 0 || port > 65535) return "Invalid port range.";
        for (Device d : deviceService.selectDevices()) {
            if (d.getId().equals(device.getId()) || d.getProtocol() == null || d.getTransport() == null || d.getPort() == null) continue;
            if (!bindsEndpoint(d.getProtocol().name())) continue;
            Map<String, Set<String>> one = new HashMap<>();
            addEndpoint(one, d.getHost(), d.getTransport().name(), d.getPort());
            String conflict = findEndpointConflict(one, host, transport, port);
            if (conflict != null) {
                return endpointConflictMessage(host, conflict, transport, port, "is already used by " + d.getName());
            }
        }
        return null;
    }

    /** 이름이 겹칠 때의 문구. 대소문자만 다른 이름은 DB 콜레이션이 겹친다고 보므로 저장할 때 한 번 더 받는다 */
    private static String duplicateNameMessage(String name) {
        return "Device name “" + name + "” is already used. Names must be unique.";
    }

    /**
     * OPC UA 게이트웨이의 하위 장비 검사(docs/OPC_UA_SIMULATION_DESIGN.md §10.4). 목록 규칙은 편집기(cts-device-form.js)와 같고,
     * 이름 충돌(게이트웨이 자신의 노드가 "하위 장비 이름." 으로 시작)은 Simulation 을 알아야 하므로 서버만 본다.
     */
    private String memberError(Device device) {
        List<Integer> ids = device.getMemberIds();
        if (ids == null || ids.isEmpty()) return null;
        Map<Integer, DeviceSettingsValidator.MemberInfo> devices = new HashMap<>();
        Map<Integer, String> names = new HashMap<>();
        for (Device d : deviceService.selectDevices()) {
            devices.put(d.getId(), new DeviceSettingsValidator.MemberInfo(d.getName(),
                    d.getProtocol() == null ? null : d.getProtocol().name()));
            names.put(d.getId(), d.getName());
        }
        List<Integer> previous = device.getId() == null ? Collections.emptyList() : deviceService.gatewayMemberIds(device.getId());
        String protocol = device.getProtocol() == null ? null : device.getProtocol().name();
        String problem = DeviceSettingsValidator.memberProblem(protocol, device.getId(), ids, devices, previous);
        if (problem != null || device.getId() == null) return problem;
        for (Simulation sim : simulationService.selectSimulationsByDeviceId(device.getId())) {
            String collision = SimulationTargetValidator.memberCollision(sim.getTarget(), ids, names);
            if (collision != null) return collision;
        }
        return null;
    }

    /** 게이트웨이의 하위 장비. 지워진 장비는 exists=false 로 낸다(편집기가 "Missing device #12" 로 보인다) */
    @RequestMapping(value = "/devices/{id}/members", method = RequestMethod.GET)
    public List<Map<String, Object>> gatewayMembers(@PathVariable Integer id) {
        Map<Integer, Device> byId = new HashMap<>();
        for (Device d : deviceService.selectDevices()) byId.put(d.getId(), d);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Integer m : deviceService.gatewayMemberIds(id)) {
            Device d = byId.get(m);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", m);
            row.put("name", d == null ? null : d.getName());
            row.put("protocol", d == null || d.getProtocol() == null ? null : d.getProtocol().name());
            row.put("enabled", d != null && d.isDeviceEnabled());
            row.put("exists", d != null);
            out.add(row);
        }
        return out;
    }

    /** 이 장비를 하위 장비로 둔 게이트웨이 이름. 장비 삭제 확인 창이 알린다(§9) */
    @RequestMapping(value = "/devices/{id}/gateways", method = RequestMethod.GET)
    public List<String> gatewaysOfMember(@PathVariable Integer id) {
        Map<Integer, Device> byId = new HashMap<>();
        for (Device d : deviceService.selectDevices()) byId.put(d.getId(), d);
        List<String> out = new ArrayList<>();
        for (Integer g : deviceService.gatewaysOfMember(id)) {
            Device d = byId.get(g);
            if (d != null) out.add(d.getName());
        }
        return out;
    }

    /**
     * 단건 저장도 편집기와 같은 규칙으로 통신 설정을 막는다. 편집기는 저장 전에 같은 규칙으로 먼저 막으므로
     * 화면을 거친 요청은 여기서 걸리지 않는다. 문구가 그대로 응답 본문이 된다(편집기는 status + 본문을 alert 한다).
     */
    private static String commSettingsError(Device device) {
        String protocol = device.getProtocol() == null ? null : device.getProtocol().name();
        return DeviceSettingsValidator.problem(protocol, device.getCommunicationSettings());
    }

    /**
     * 클라이언트 검증과 동일한 규칙으로 batch 를 검사한다. 통신 설정은 장비 편집기가 기준이다(DeviceSettingsValidator).
     * 화면(batchAddDevices.html)이 같은 규칙을 JS 로 들고 있어 입력 즉시 피드백을 주고,
     * 이 메서드는 batchInsert 직전에 DB 를 지키는 최종 관문 역할을 한다.
     * 반환값의 각 행에는 error(통과 시 null)가 들어간다.
     */
    @RequestMapping(value = "/device/batchValidate", method = RequestMethod.POST)
    public Map<String, Object> batchValidate(@RequestBody Map<String, Object> body) {
        return validateBatch(asRowList(body.get("devices")), asRowList(body.get("simulations")));
    }

    private Map<String, Object> validateBatch(List<Map<String, Object>> devices,
                                              List<Map<String, Object>> simulations) {
        List<Device> registered = deviceService.selectDevices();
        Set<String> existingNames = registered.stream()
                .map(Device::getName).collect(Collectors.toSet());
        // 바인딩 엔드포인트(host + transport + port)는 머신 전체에서 유일해야 함.
        // transport|port -> 그 조합에 바인딩된 host 집합. 와일드카드 충돌 판정을 위해 host 를 따로 모은다.
        // DB 는 device 고유 엔드포인트가 없으므로 제외.
        Map<String, Set<String>> existingEndpoints = new HashMap<>();
        registered.stream()
                .filter(d -> d.getTransport() != null && d.getPort() != null && d.getProtocol() != null)
                .filter(d -> bindsEndpoint(d.getProtocol().name()))
                .forEach(d -> addEndpoint(existingEndpoints, d.getHost(), d.getTransport().name(), d.getPort()));

        Set<String> seenNames = new HashSet<>();
        Map<String, Set<String>> seenEndpoints = new HashMap<>();
        // 템플릿의 simulation 은 '이 파일에서 새로 만들어지는 device' 만 참조할 수 있다.
        // 기존 device 에 simulation 을 추가하는 일은 Simulations 페이지의 batch add 가 담당한다.
        // 덕분에 simulation 이름 중복도 파일 내에서만 검사하면 충분해진다 (신규 device 엔 기존 simulation 이 없으므로).
        Set<String> allowedDeviceNames = new HashSet<>();
        // simulation 검증용. 아직 저장 전이라 파일의 행으로 만든다(프로토콜·통신 설정만 쓴다)
        Map<String, Device> fileDevices = new HashMap<>();

        List<Map<String, Object>> devicesOut = new ArrayList<>();
        for (Map<String, Object> d : devices) {
            Map<String, Object> row = new LinkedHashMap<>(d);
            String error = validateDeviceRow(d, existingNames, seenNames, existingEndpoints, seenEndpoints);
            if (error == null) error = batchMemberError(d, registered);
            row.put("error", error);
            devicesOut.add(row);
            if (error == null) {
                String name = asString(d.get("name"));
                if (name != null) {
                    seenNames.add(name);
                    allowedDeviceNames.add(name);
                    try {
                        fileDevices.put(name, buildDeviceFromMap(d, null));
                    } catch (Exception ignored) {
                        // 행 검증을 통과했으면 만들 수 있다. 못 만들면 simulation 의 타입 검증만 건너뛴다
                    }
                }
                String protocol = asString(d.get("protocol"));
                if (bindsEndpoint(protocol) && d.get("port") instanceof Number) {
                    addEndpoint(seenEndpoints, asString(d.get("host")), asString(d.get("transport")),
                            ((Number) d.get("port")).intValue());
                }
            }
        }

        List<Map<String, Object>> simsOut = new ArrayList<>();
        Set<String> seenSimKeys = new HashSet<>();
        for (Map<String, Object> s : simulations) {
            Map<String, Object> row = new LinkedHashMap<>(s);
            String error = validateSimulationRow(s, allowedDeviceNames, existingNames, seenSimKeys);
            Device fileDevice = fileDevices.get(asString(s.get("deviceName")));
            if (error == null && fileDevice != null) error = validateSimulationOf(s, fileDevice, null);
            row.put("error", error);
            simsOut.add(row);
            if (error == null) {
                seenSimKeys.add(simKey(asString(s.get("deviceName")), asString(s.get("name"))));
            }
        }

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("devices", devicesOut);
        response.put("simulations", simsOut);
        return response;
    }

    /**
     * 장비(+Simulation) 일괄 등록. 모두 다시 검사하고, 하나라도 걸리면 아무것도 넣지 않고 400 {error, problems} 로 거절한다.
     * 넣을 때는 한 트랜잭션이고(AllOrNothing), 장비 기동·시뮬레이션 시작은 커밋 뒤에 한다. docs/BULK_ATOMICITY_PLAN.md §3
     */
    @RequestMapping(value = "/device/batchInsert", method = RequestMethod.POST)
    public Map<String, Object> batchInsert(@RequestBody Map<String, Object> body) {
        Integer groupId = ((Number) body.get("groupId")).intValue();
        Group group = new Group();
        group.setId(groupId);
        List<Map<String, Object>> devices = asRowList(body.get("devices"));
        List<Map<String, Object>> simulations = asRowList(body.get("simulations"));

        // insert 직전 최종 검증 — 화면 검증이 우회되거나, 그 사이 다른 등록이 끼어들었어도 DB 를 지킨다
        Map<String, Object> validated = validateBatch(devices, simulations);
        List<String> problems = new ArrayList<>();
        problems.addAll(rowProblems("device", devices, asRowList(validated.get("devices"))));
        problems.addAll(rowProblems("simulation", simulations, asRowList(validated.get("simulations"))));
        // 템플릿의 simulation 은 이 파일의 장비만 가리킬 수 있다(검사가 막지만, 파일에 장비가 없는 경우까지 여기서 본다)
        Set<String> fileDevices = devices.stream().map(d -> asString(d.get("name"))).collect(Collectors.toSet());
        for (Map<String, Object> sm : simulations) {
            String devName = asString(sm.get("deviceName"));
            if (!fileDevices.contains(devName)) {
                problems.add("simulation " + asString(sm.get("name")) + ": device '" + devName + "' is not in this file.");
            }
        }
        BatchRefusedException.throwIfAny(problems);

        return allOrNothing.run(() -> {
            // 이 batch 에서 만든 장비만 담는다. simulation 수천 건마다 장비를 다시 SELECT 하지 않도록 캐시한다
            Map<String, Device> nameToDevice = new HashMap<>();
            List<Device> registered = deviceService.selectDevices();
            List<Map<String, Object>> createdDevices = new ArrayList<>();
            int rows = 0;
            for (Map<String, Object> dm : devices) {
                Device device = buildDeviceFromMap(dm, group);
                device.setMemberIds(batchMemberIds(dm, registered, null));
                deviceService.insertDevice(device);
                nameToDevice.put(device.getName(), device);
                Map<String, Object> info = new LinkedHashMap<>();
                info.put("id", device.getId());
                info.put("name", device.getName());
                createdDevices.add(info);
                allOrNothing.checkpoint(++rows);
            }
            List<Map<String, Object>> createdSims = new ArrayList<>();
            for (Map<String, Object> sm : simulations) {
                String devName = asString(sm.get("deviceName"));
                Device device = nameToDevice.get(devName);
                Simulation sim = buildSimulationFromMap(sm, device.getId());
                simulationService.insertSimulation(sim, device);
                Map<String, Object> info = new LinkedHashMap<>();
                info.put("id", sim.getId());
                info.put("name", sim.getName());
                info.put("deviceName", devName);
                createdSims.add(info);
                allOrNothing.checkpoint(++rows);
            }
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("createdDevices", createdDevices);
            response.put("createdSimulations", createdSims);
            return response;
        });
    }

    /** 검사 결과의 행마다 "kind 이름: 문구" */
    private static List<String> rowProblems(String kind, List<Map<String, Object>> rows, List<Map<String, Object>> checks) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < rows.size(); i++) {
            String error = i < checks.size() ? asString(checks.get(i).get("error")) : null;
            if (error != null) out.add(kind + " " + asString(rows.get(i).get("name")) + ": " + error);
        }
        return out;
    }

    // ──────────────────────────────────────────────────────────────────────
    //  Simulation batch add — 이미 등록된 device 하나에 simulation 을 대량 추가한다.
    //  (device batch add 는 파일 내 신규 device 만 다루므로 이쪽이 기존 device 담당)
    // ──────────────────────────────────────────────────────────────────────

    @RequestMapping(value = "/simulation/batchValidate", method = RequestMethod.POST)
    public Map<String, Object> simulationBatchValidate(@RequestBody Map<String, Object> body) {
        Integer deviceId = ((Number) body.get("deviceId")).intValue();
        return validateSimulationBatch(deviceId, asRowList(body.get("simulations")));
    }

    /** simulation 의 device 를 DB 에서 읽는다. 없으면 null. */
    private Device deviceOf(Integer deviceId) {
        return deviceId == null ? null : deviceService.selectDevice(deviceId);
    }

    private Map<String, Object> validateSimulationBatch(Integer deviceId,
                                                       List<Map<String, Object>> simulations) {
        // (name, device_id) UNIQUE 이므로 이 device 의 기존 simulation 이름과도 비교해야 한다
        Set<String> existingNames = simulationService.selectSimulationsByDeviceId(deviceId).stream()
                .map(Simulation::getName).collect(Collectors.toSet());
        Set<String> seenNames = new HashSet<>();
        Device batchDevice = deviceOf(deviceId);
        // EtherNet/IP 는 태그 하나에 Simulation 하나다. 기존 것과 파일 안의 것을 함께 본다
        boolean eip = batchDevice != null && batchDevice.getProtocol() == Protocol.ETHERNET_IP;
        Set<String> usedTags = new HashSet<>();
        if (eip) {
            for (Simulation existing : simulationService.selectSimulationsByDeviceId(deviceId)) {
                usedTags.add(EthernetIPTypes.tagOf(existing.getTarget()));
            }
        }

        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> s : simulations) {
            Map<String, Object> row = new LinkedHashMap<>(s);
            String error = validateSimulationBatchRow(s, existingNames, seenNames);
            if (error == null) error = validateSimulationOf(s, batchDevice, deviceId);
            String tag = eip ? EthernetIPTypes.tagOf(asString(s.get("target"))) : null;
            if (error == null && tag != null && usedTags.contains(tag)) {
                error = "Tag \"" + tag + "\" is already used on this device. A tag has one data type, so it can be registered once.";
            }
            row.put("error", error);
            out.add(row);
            if (error == null) {
                seenNames.add(asString(s.get("name")));
                if (tag != null) usedTags.add(tag);
            }
        }

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("simulations", out);
        return response;
    }

    /**
     * 일괄 등록 행을 저장될 Simulation 으로 만들어 단건 등록과 같은 검증을 한다 — target 형식,
     * data_type 이 target 에 맞는지, 정책의 값이 그 타입에 맞는지.
     */
    private String validateSimulationOf(Map<String, Object> row, Device device, Integer deviceId) {
        Simulation sim;
        try {
            sim = buildSimulationFromMap(row, deviceId);
        } catch (Exception e) {
            return "Invalid simulation: " + e.getMessage();
        }
        return simulationTargetValidator.validate(device, sim);
    }

    @SuppressWarnings("unchecked")
    private String validateSimulationBatchRow(Map<String, Object> s,
                                              Set<String> existingNames, Set<String> seenNames) {
        String name = asString(s.get("name"));
        if (name == null || name.trim().isEmpty()) return "Missing name.";
        if (existingNames.contains(name)) return "Duplicated simulation name (already on this device).";
        if (seenNames.contains(name)) return "Duplicated simulation name in file.";

        if (blank(s.get("target"))) return "Missing target.";
        return simulationValueError(s);
    }

    /**
     * 일괄 등록 행의 interval·정책·값. Simulation 일괄 등록과 장비 일괄 등록의 Simulation 시트가 같이 쓴다.
     * 같은 규칙·문구가 static/js/cts-batch-rows.js 의 valueError 에 있다.
     */
    @SuppressWarnings("unchecked")
    private String simulationValueError(Map<String, Object> s) {
        Double interval = num(s.get("interval"));
        if (interval == null) return "interval must be a number.";
        if (interval < 1) return "interval must be >= 1.";
        if (interval > SimulationTargetValidator.MAX_INTERVAL) return "interval must be <= " + SimulationTargetValidator.MAX_INTERVAL + ".";
        if (interval != Math.rint(interval)) return "interval must be a whole number.";

        Map<String, Object> p = s;
        Object policiesObj = s.get("policies");
        if (policiesObj instanceof List && !((List<Object>) policiesObj).isEmpty()) {
            Object first = ((List<Object>) policiesObj).get(0);
            if (first instanceof Map) p = (Map<String, Object>) first;
        }

        String policy = asString(p.get("policy"));
        if (policy == null || policy.isEmpty()) return "Missing policy.";
        try { Policy.valueOf(policy); } catch (Exception e) { return "Invalid policy: " + policy; }

        String dt = asString(p.get("data_type"));
        if (dt != null && !dt.isEmpty()) {
            try { DataType.valueOf(dt); } catch (Exception e) { return "Invalid data_type: " + dt; }
        }

        // 정책별 필수값 — GroupedSimulationJob.parseAndMakeValue 가 실제로 읽는 항목
        if ("STATIC".equals(policy)) {
            if (num(p.get("value")) == null) return "STATIC policy requires a numeric 'value'.";
        } else if ("SEQUENCE".equals(policy)) {
            if (parseNumberList(p.get("value")) == null) {
                return "SEQUENCE policy requires 'value' as a non-empty array of numbers.";
            }
        } else {
            // RANDOM: range[0]=low range[1]=high, ACCUMULATE: range[0]=start range[1]=step
            Object rangeObj = p.get("range");
            if (!(rangeObj instanceof List) || ((List<Object>) rangeObj).size() < 2) {
                return policy + " policy requires 'range' with 2 numbers.";
            }
            List<Object> r = (List<Object>) rangeObj;
            Double lo = num(r.get(0)), hi = num(r.get(1));
            if (lo == null || hi == null) return policy + " policy 'range' must be numeric.";
            if ("RANDOM".equals(policy) && lo > hi) return "RANDOM policy 'range' low must be <= high.";
        }
        return null;
    }

    /**
     * 기존 장비 하나에 Simulation 일괄 등록. 하나라도 걸리면 아무것도 넣지 않고 400 {error, problems}.
     * 한 트랜잭션으로 넣고, 시작과 색인은 커밋 뒤에 한다. docs/BULK_ATOMICITY_PLAN.md §3
     */
    @RequestMapping(value = "/simulation/batchInsert", method = RequestMethod.POST)
    public Map<String, Object> simulationBatchInsert(@RequestBody Map<String, Object> body) {
        Integer deviceId = ((Number) body.get("deviceId")).intValue();
        List<Map<String, Object>> simulations = asRowList(body.get("simulations"));

        // insert 직전 최종 검증 — 화면 검증이 우회되거나 그 사이 다른 등록이 끼어들었어도 DB 를 지킨다
        List<Map<String, Object>> checks =
                asRowList(validateSimulationBatch(deviceId, simulations).get("simulations"));
        BatchRefusedException.throwIfAny(rowProblems("simulation", simulations, checks));

        Device device = deviceService.getDevice(deviceId);
        return allOrNothing.run(() -> {
            List<Map<String, Object>> created = new ArrayList<>();
            int rows = 0;
            for (Map<String, Object> sm : simulations) {
                Simulation sim = buildSimulationFromMap(sm, deviceId);
                simulationService.insertSimulation(sim, device);
                Map<String, Object> info = new LinkedHashMap<>();
                info.put("id", sim.getId());
                info.put("name", sim.getName());
                created.add(info);
                allOrNothing.checkpoint(++rows);
            }
            // 대량 적재는 건마다 색인을 다시 만들면 O(n^2) 이 되므로 끝나고 한 번만 부른다(커밋 뒤)
            simulationService.reindexDevice(deviceId);
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("created", created);
            return response;
        });
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> asRowList(Object o) {
        if (o instanceof List) return (List<Map<String, Object>>) o;
        return Collections.emptyList();
    }

    private static String asString(Object o) {
        return o == null ? null : o.toString();
    }

    private static String transportPortKey(String transport, Integer port) {
        return transport + "|" + port;
    }

    private static String normHost(String host) {
        return host == null ? "" : host.trim();
    }

    /**
     * 모든 인터페이스에 바인딩되는 host 인지.
     * 와일드카드로 바인딩하면 해당 transport/port 를 인터페이스 전체에서 점유하므로,
     * 같은 transport/port 를 쓰는 다른 어떤 host 와도 충돌한다.
     */
    private static boolean isWildcardHost(String host) {
        String h = normHost(host);
        return h.equals("0.0.0.0") || h.equals("::") || h.equals("[::]") || h.equals("*");
    }

    private static void addEndpoint(Map<String, Set<String>> map, String host, String transport, Integer port) {
        map.computeIfAbsent(transportPortKey(transport, port), k -> new HashSet<>()).add(normHost(host));
    }

    /** 충돌하는 상대 host 를 반환한다. 충돌이 없으면 null. */
    private static String findEndpointConflict(Map<String, Set<String>> map,
                                               String host, String transport, Integer port) {
        Set<String> hosts = map.get(transportPortKey(transport, port));
        if (hosts == null || hosts.isEmpty()) return null;
        String h = normHost(host);
        // 신규가 와일드카드면 이미 등록된 아무 host 와도 충돌
        if (isWildcardHost(h)) return hosts.iterator().next();
        if (hosts.contains(h)) return h;
        // 기존 쪽이 와일드카드면 특정 IP 도 바인딩 불가
        for (String existing : hosts) {
            if (isWildcardHost(existing)) return existing;
        }
        return null;
    }

    private static String endpointConflictMessage(String host, String conflictHost,
                                                  String transport, int port, String what) {
        String h = normHost(host);
        String self = h + ":" + port + "/" + transport;
        if (h.equals(conflictHost)) {
            return "Endpoint " + self + " " + what + ".";
        }
        return "Endpoint " + self + " " + what + " — conflicts with " + conflictHost + ":" + port
                + "/" + transport + " (wildcard host binds all interfaces).";
    }

    // device_editor.html 의 PROTOCOLS[].transports 와 같은 조합 제약
    private static final Map<String, Set<String>> TRANSPORT_PROTOCOLS;
    static {
        Map<String, Set<String>> m = new HashMap<>();
        m.put("TCP", new HashSet<>(Arrays.asList("GENERIC", "MODBUS", "XGT_PLC", "DAEYUN_RCU", "DB", "ETHERNET_IP", "OPC_UA")));
        m.put("UDP", new HashSet<>(Arrays.asList("GENERIC", "MODBUS", "XGT_PLC", "SNMP", "BACNET", "OPC_AGENT", "DB")));
        TRANSPORT_PROTOCOLS = Collections.unmodifiableMap(m);
    }

    /**
     * host/transport/port 가 이 device 만의 바인딩 엔드포인트인지.
     * DB 는 엔드포인트 중복 검사(및 host/port 형식 검사) 대상이 아니다.
     * 외부 DB 서버로 접속하는 클라이언트라 host/port 가 바인딩과 무관하다(device_editor 에서도 입력란을 숨긴다).
     * BACNET 도 device 마다 자기 포트에 뜨므로 검사한다(docs/BACNET_DEVICE_ENDPOINT_DESIGN.md).
     */
    private static boolean bindsEndpoint(String protocol) {
        return !"DB".equals(protocol);
    }

    private static boolean blank(Object o) {
        return o == null || o.toString().trim().isEmpty();
    }

    private static Double num(Object o) {
        if (o instanceof Number) return ((Number) o).doubleValue();
        if (o instanceof String) {
            try { return Double.parseDouble(((String) o).trim()); } catch (Exception e) { return null; }
        }
        return null;
    }

    /** 통신 설정. 규칙·문구는 장비 편집기가 기준이다 — DeviceSettingsValidator */
    private String validateCommSettings(String protocol, Object csRaw) {
        return DeviceSettingsValidator.problem(protocol, csRaw);
    }

    private String validateDeviceRow(Map<String, Object> d,
                                     Set<String> existingNames, Set<String> seenNames,
                                     Map<String, Set<String>> existingEndpoints,
                                     Map<String, Set<String>> seenEndpoints) {
        String name = asString(d.get("name"));
        if (name == null || name.trim().isEmpty()) return "Missing name.";
        if (existingNames.contains(name)) return "Duplicated device name (already exists).";
        if (seenNames.contains(name)) return "Duplicated device name in file.";

        String transport = asString(d.get("transport"));
        if (transport == null) return "Invalid transport.";
        try { Transport.valueOf(transport); } catch (Exception e) { return "Invalid transport."; }

        String protocol = asString(d.get("protocol"));
        if (protocol == null) return "Invalid protocol.";
        try { Protocol.valueOf(protocol); } catch (Exception e) { return "Invalid protocol."; }

        Set<String> allowedForTransport = TRANSPORT_PROTOCOLS.get(transport);
        if (allowedForTransport != null && !allowedForTransport.contains(protocol)) {
            return protocol + " is not supported over " + transport + ".";
        }

        // DB 는 host/port 가 device 고유 엔드포인트가 아니므로 형식·중복 검사 모두 생략
        if (bindsEndpoint(protocol)) {
            String host = asString(d.get("host"));
            if (host == null || host.trim().isEmpty()) return "Missing host.";

            Object portObj = d.get("port");
            if (!(portObj instanceof Number)) return "Invalid port.";
            int port = ((Number) portObj).intValue();
            if (port < 0 || port > 65535) return "Invalid port range.";

            String conflict = findEndpointConflict(existingEndpoints, host, transport, port);
            if (conflict != null) {
                return endpointConflictMessage(host, conflict, transport, port, "already used by another device");
            }
            conflict = findEndpointConflict(seenEndpoints, host, transport, port);
            if (conflict != null) {
                return endpointConflictMessage(host, conflict, transport, port, "duplicated in file");
            }
        }

        return validateCommSettings(protocol, d.get("communicationSettings"));
    }

    /** simulation 은 device 안에서만 이름이 유일해야 한다 (DB 제약: UNIQUE(name, device_id)). */
    private static String simKey(String deviceName, String simName) {
        return deviceName + "\u0000" + simName;
    }

    @SuppressWarnings("unchecked")
    private String validateSimulationRow(Map<String, Object> s,
                                         Set<String> allowedDeviceNames,
                                         Set<String> registeredNames,
                                         Set<String> seenSimKeys) {
        String deviceName = asString(s.get("deviceName"));
        if (deviceName == null || deviceName.isEmpty()) return "Missing deviceName.";
        if (!allowedDeviceNames.contains(deviceName)) {
            if (registeredNames.contains(deviceName)) {
                return "Device '" + deviceName + "' already exists — add its simulations from the Simulations page.";
            }
            return "Unknown device: " + deviceName;
        }
        String name = asString(s.get("name"));
        if (name == null || name.isEmpty()) return "Missing simulation name.";
        if (seenSimKeys.contains(simKey(deviceName, name))) {
            return "Duplicated simulation name '" + name + "' for device '" + deviceName + "' in file.";
        }

        if (blank(s.get("target"))) return "Missing target.";
        // interval·정책·값은 Simulation 일괄 등록과 같은 규칙이다(range 가 숫자인지 등)
        return simulationValueError(s);
    }

    @SuppressWarnings("unchecked")
    /**
     * 일괄 등록의 members 열(장비 이름을 쉼표로). 이미 등록된 장비만 고른다. 이름을 id 로 바꾼 뒤 편집기와 같은 규칙을 탄다
     * (OPC UA 설계 §10.4). batchAddDevices.html 의 validateMembers 와 같은 순서·문구다.
     */
    private static String batchMemberError(Map<String, Object> row, List<Device> registered) {
        List<String> missing = new ArrayList<>();
        List<Integer> ids = batchMemberIds(row, registered, missing);
        if (!missing.isEmpty()) return "Member device \"" + missing.get(0) + "\" does not exist.";
        if (ids == null || ids.isEmpty()) return null;
        Map<Integer, DeviceSettingsValidator.MemberInfo> info = new HashMap<>();
        for (Device d : registered) {
            info.put(d.getId(), new DeviceSettingsValidator.MemberInfo(d.getName(), d.getProtocol() == null ? null : d.getProtocol().name()));
        }
        return DeviceSettingsValidator.memberProblem(asString(row.get("protocol")), null, ids, info, Collections.emptyList());
    }

    /** members 열을 id 목록으로. 비어 있으면 null(하위 장비를 건드리지 않는다). 없는 이름은 missing 에 모은다 */
    private static List<Integer> batchMemberIds(Map<String, Object> row, List<Device> registered, List<String> missing) {
        String raw = asString(row.get("members"));
        if (raw == null || raw.trim().isEmpty()) return null;
        Map<String, Integer> byName = new HashMap<>();
        for (Device d : registered) byName.put(d.getName(), d.getId());
        List<Integer> ids = new ArrayList<>();
        for (String name : raw.split(",")) {
            String n = name.trim();
            if (n.isEmpty()) continue;
            Integer id = byName.get(n);
            if (id == null) {
                if (missing != null) missing.add(n);
                continue;
            }
            ids.add(id);
        }
        return ids;
    }

    private Device buildDeviceFromMap(Map<String, Object> m, Group group) {
        Device d = new Device();
        d.setName(asString(m.get("name")));
        d.setHost(asString(m.get("host")));
        d.setTransport(Transport.valueOf(asString(m.get("transport"))));
        d.setProtocol(Protocol.valueOf(asString(m.get("protocol"))));
        d.setPort(((Number) m.get("port")).intValue());
        Object enabledObj = m.get("enabled");
        d.setEnabled(enabledObj instanceof Number ? ((Number) enabledObj).intValue() : 0);
        d.setLog(0);
        Object cs = m.get("communicationSettings");
        if (cs instanceof Map) {
            d.setCommunicationSettings((Map<Object, Object>) cs);
        } else if (cs instanceof String && !((String) cs).isEmpty()) {
            d.setCommunicationSettings(new Gson().fromJson((String) cs, Map.class));
        } else {
            d.setCommunicationSettings(new HashMap<>());
        }
        d.setGroup(group);
        return d;
    }

    @SuppressWarnings("unchecked")
    private Simulation buildSimulationFromMap(Map<String, Object> m, Integer deviceId) {
        Simulation sim = new Simulation();
        sim.setName(asString(m.get("name")));
        sim.setTarget(asString(m.get("target")));
        Object interval = m.get("interval");
        if (interval instanceof Number) sim.setInterval(((Number) interval).intValue());
        Object enabled = m.get("enabled");
        if (enabled instanceof Number) sim.setEnabled(((Number) enabled).intValue());
        // stopOnControl 은 Simulation 의 최상위 필드다 (SimulationPolicy 에는 없다)
        Object stopOnControl = m.get("stopOnControl");
        if (stopOnControl instanceof Number) sim.setStopOnControl(((Number) stopOnControl).intValue());
        // Read only(엑셀 열 read_only). 0/1 이 아니거나 OPC UA 가 아닌 장비에 1 이면 검사기가 막는다
        Object readOnlyRaw = m.get("readOnly");
        if (!blank(readOnlyRaw)) {
            Double readOnly = num(readOnlyRaw);
            // 숫자가 아니거나 0·1 밖(1.5 포함)이면 -1 로 두어 검사기가 "Read only must be 0 or 1." 로 막게 한다
            sim.setReadOnly(readOnly != null && readOnly == Math.rint(readOnly) ? readOnly.intValue() : -1);
        }

        List<SimulationPolicy> policies = new ArrayList<>();
        Object policiesObj = m.get("policies");
        if (policiesObj instanceof List) {
            for (Object po : (List<Object>) policiesObj) {
                if (po instanceof Map) policies.add(new Gson().fromJson(new Gson().toJson(po), SimulationPolicy.class));
            }
        }
        sim.setPolicies(policies);

        Device dev = new Device();
        dev.setId(deviceId);
        sim.setDevice(dev);
        return sim;
    }

    /**
     * 디바이스와 딸린 것(시뮬레이션·에러 시뮬레이션·Test Plan 의 해당 Action)을 지운다.
     * Action 이 하나도 안 남아 통째로 사라진 Plan 이 있으면 그 이름을 돌려준다 — 화면이 알린다.
     */
    @RequestMapping(value = "/device/deleteDevice/{id}", method = RequestMethod.DELETE)
    public Map<String, Object> deleteDevice(@PathVariable Integer id) {
        List<String> deletedPlans = deviceService.deleteDevice(id);
        Map<String, Object> res = new HashMap<>();
        res.put("id", id);
        res.put("deletedPlans", deletedPlans);
        return res;
    }

    @RequestMapping(value = "/device/updateDevice", method = RequestMethod.POST)
    public ResponseEntity<?> updateDevice(@RequestBody Device device) {
        String error = nameError(device);
        if (error == null) error = endpointError(device);
        if (error == null) error = commSettingsError(device);
        if (error == null) error = memberError(device);
        if (error != null) return ResponseEntity.badRequest().body(error);
        try {
            deviceService.updateDevice(device);
        } catch (DataIntegrityViolationException e) {
            return ResponseEntity.badRequest().body(duplicateNameMessage(device.getName()));
        }
        return ResponseEntity.ok(device);
    }

    /** 여러 장비 삭제 {@code {"ids": [...]}}. 한 트랜잭션이고 하나라도 실패하면 아무것도 지우지 않는다. 사라진 Test Plan 이름을 돌려준다 */
    @RequestMapping(value = "/device/bulk/delete", method = RequestMethod.POST)
    public Map<String, Object> deleteDevices(@RequestBody Map<String, Object> body) {
        List<Integer> ids = BulkRequest.ids(body, "No devices selected.");
        List<String> problems = new ArrayList<>();
        for (Integer id : ids) if (deviceService.getDevice(id) == null) problems.add("Device " + id + " does not exist.");
        BatchRefusedException.throwIfAny(problems);
        return allOrNothing.run(() -> {
            List<String> dropped = new ArrayList<>();
            for (Integer id : ids) dropped.addAll(deviceService.deleteDevice(id));
            Map<String, Object> out = BulkRequest.result("deleted", ids.size());
            out.put("deletedPlans", dropped);
            return out;
        });
    }

    /** 여러 장비 켜기/끄기 {@code {"items": [{"id", "enabled"}]}}. 한 트랜잭션이고, 장비를 내리고 올리는 일은 커밋 뒤에 한다 */
    @RequestMapping(value = "/device/bulk/enabled", method = RequestMethod.POST)
    public Map<String, Object> setDevicesEnabled(@RequestBody Map<String, Object> body) {
        List<String> problems = new ArrayList<>();
        Map<Integer, Integer> items = BulkRequest.enabled(body, "Device", "No devices selected.", problems);
        for (Integer id : items.keySet()) if (deviceService.getDevice(id) == null) problems.add("Device " + id + " does not exist.");
        BatchRefusedException.throwIfAny(problems);
        return allOrNothing.run(() -> {
            items.forEach((id, enabled) -> deviceService.updateDeviceEnabled(enabled, id));
            return BulkRequest.result("updated", items.size());
        });
    }

    @RequestMapping(value = "/device/getEnabled/{id}", method = RequestMethod.GET)
    public Boolean selectDeviceEnabled(@PathVariable Integer id) {
        return deviceService.selectDeviceEnabled(id);
    }

    @RequestMapping(value = "/device/setEnabled/{id}/{enabled}", method = RequestMethod.POST)
    public Integer updateDeviceEnabled(@PathVariable Integer id, @PathVariable Integer enabled) {
        deviceService.updateDeviceEnabled(enabled, id);
        return enabled;
    }

    @RequestMapping(value = "/device/devices", method = RequestMethod.GET)
    public List<Device> getDevices() {
        return deviceService.selectDevices();
    }

    /**
     * 한 장비의 시뮬레이션 목록. device 는 빼고 보낸다 — 줄마다 같은 장비를 통째로 반복하느라
     * 응답의 절반이 중복이었다 (SimulationListItem 참고).
     */
    @RequestMapping(value = "/simulation/simulations/{deviceId}")
    public List<SimulationListItem> getSimulationsByDeviceId(@PathVariable Integer deviceId) {
        return simulationService.selectSimulationsByDeviceId(deviceId).stream()
                .map(SimulationListItem::new)
                .collect(java.util.stream.Collectors.toList());
    }

    @RequestMapping(value = "/simulation/addSimulation", method = RequestMethod.PUT)
    public ResponseEntity<?> addSimulation(@RequestBody Simulation simulation) {
        String error = validateSimulationTarget(simulation);
        if (error != null) return ResponseEntity.badRequest().body(error);
        simulationService.insertSimulation(simulation);
        return ResponseEntity.ok(simulation);
    }

    @RequestMapping(value = "/simulation/updateSimulation", method = RequestMethod.POST)
    public ResponseEntity<?> updateSimulation(@RequestBody Simulation simulation) {
        String error = validateSimulationTarget(simulation);
        if (error != null) return ResponseEntity.badRequest().body(error);
        simulationService.updateSimulation(simulation);
        return ResponseEntity.ok(simulation);
    }

    /** 편집기가 저장 전에 부른다. 저장 경로(/saveSimulation)와 같은 검증이다. 문제없으면 error 가 null. */
    @RequestMapping(value = "/simulation/validate", method = RequestMethod.POST)
    public Map<String, Object> validateSimulation(@RequestBody Simulation simulation) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("error", validateSimulationTarget(simulation));
        return response;
    }

    /** 단건 등록/수정용 target 검증. device 는 보통 id 만 실려오므로 protocol 은 DB 에서 읽는다. */
    private String validateSimulationTarget(Simulation simulation) {
        if (simulation == null || simulation.getDevice() == null) return null;
        Device device = deviceOf(simulation.getDevice().getId());
        String error = SimulationTargetValidator.intervalError(simulation.getInterval());
        if (error == null) error = simulationService.duplicateNameError(simulation, device);
        if (error == null) error = simulationTargetValidator.validate(device, simulation);
        return error != null ? error : simulationService.duplicateTagError(simulation, device);
    }

    @RequestMapping(value = "/simulation/deleteSimulation/{id}", method = RequestMethod.DELETE)
    public Integer deleteSimulation(@PathVariable Integer id) {
        simulationService.deleteSimulation(id);
        return id;
    }

    /** 여러 Simulation 삭제 {@code {"ids": [...]}}. 그것을 대상으로 한 값 에러도 함께 지운다. 한 트랜잭션 */
    @RequestMapping(value = "/simulation/bulk/delete", method = RequestMethod.POST)
    public Map<String, Object> deleteSimulations(@RequestBody Map<String, Object> body) {
        List<Integer> ids = BulkRequest.ids(body, "No simulations selected.");
        BatchRefusedException.throwIfAny(missingSimulations(ids));
        return allOrNothing.run(() -> {
            for (Integer id : ids) simulationService.deleteSimulation(id);
            return BulkRequest.result("deleted", ids.size());
        });
    }

    /** 여러 Simulation 켜기/끄기 {@code {"items": [{"id", "enabled"}]}}. 한 트랜잭션이고 시작·정지는 커밋 뒤에 한다 */
    @RequestMapping(value = "/simulation/bulk/enabled", method = RequestMethod.POST)
    public Map<String, Object> setSimulationsEnabled(@RequestBody Map<String, Object> body) {
        List<String> problems = new ArrayList<>();
        Map<Integer, Integer> items = BulkRequest.enabled(body, "Simulation", "No simulations selected.", problems);
        problems.addAll(missingSimulations(new ArrayList<>(items.keySet())));
        BatchRefusedException.throwIfAny(problems);
        return allOrNothing.run(() -> {
            items.forEach((id, enabled) -> {
                Simulation simulation = simulationService.selectSimulation(id);
                simulation.setEnabled(enabled);
                simulationService.updateSimulation(simulation);
            });
            return BulkRequest.result("updated", items.size());
        });
    }

    private List<String> missingSimulations(List<Integer> ids) {
        List<String> out = new ArrayList<>();
        for (Integer id : ids) {
            try {
                simulationService.selectSimulation(id);
            } catch (EntityNotFoundException e) {
                out.add("Simulation " + id + " does not exist.");
            }
        }
        return out;
    }

    @RequestMapping(value = "/simulation/getEnabled/{id}", method = RequestMethod.GET)
    public Boolean selectSimulationEnabled(@PathVariable Integer id) {
        return simulationService.selectSimulationEnabled(id);
    }

    @RequestMapping(value = "/simulation/setEnabled/{id}/{enabled}", method = RequestMethod.POST)
    public Integer updateSimulationEnabled(@PathVariable Integer id, @PathVariable Integer enabled) {
        Simulation simulation = simulationService.selectSimulation(id);
        simulation.setEnabled(enabled);
        simulationService.updateSimulation(simulation);
        return enabled;
    }

    /** 그 주소·포트가 지금 열려 있는가. 판정은 {@link SocketProbe}(운영체제와 무관) */
    @RequestMapping(value = "/socketTest", method = RequestMethod.GET)
    public Boolean socketTest(@RequestParam("host") String host,
                              @RequestParam("transport") String transport,
                              @RequestParam("port") Integer port) {
        return SocketProbe.isListening(host, transport, port);
    }

    @RequestMapping(value = "/sessions/{id}", method = RequestMethod.GET)
    public List<Session> sessions(@PathVariable("id") Integer id) {
        IOServer server = ioServerInstances.getServers().get(id);
        List<Session> sessions = new ArrayList<>();
        if (server != null) {
            for (InetSocketAddress remote : server.getSessions().keySet()) {
                Session session = new Session();
                session.setRemoteHost(remote.getHostName());
                session.setRemotePort(remote.getPort());
                session.setUptime(System.currentTimeMillis() - server.getSessions().get(remote));
                MkHandler handler_target = null;
                for (ChannelInboundHandlerAdapter handler : server.getHandlers()) {
                    MkHandler mkHandler = (MkHandler) handler;
                    if (mkHandler.getContext().channel().remoteAddress().equals(remote)) {
                        handler_target = mkHandler;
                    }
                }
                MkDecoderInterface decoder_target = null;
                for (ChannelInboundHandlerAdapter decoder : server.getDecoders()) {
                    MkDecoderInterface mkDecoder = (MkDecoderInterface) decoder;
                    if (mkDecoder.getContext().channel().remoteAddress().equals(remote)) {
                        decoder_target = mkDecoder;
                    }
                }
                if (handler_target != null && decoder_target != null) {
                    session.setTx(handler_target.getTxCounter());
                    session.setRx(decoder_target.getRxCounter());
                    sessions.add(session);
                }
            }
        }
        return sessions;
    }

    @RequestMapping(value = "/disconnect/{server}/{remoteAddr}", method = RequestMethod.DELETE)
    public Boolean disconnect(@PathVariable Integer server, @PathVariable String remoteAddr) {
        AtomicBoolean ret = new AtomicBoolean(false);
        ioServerInstances.getServerInstance(server).ifPresent(s->{
            for (ChannelInboundHandlerAdapter handler : s.getHandlers()) {
                MkHandler mkHandler = (MkHandler) handler;
                InetSocketAddress addr = (InetSocketAddress) mkHandler.getContext().channel().remoteAddress();

                if (remoteAddr.equals(addr.getHostName() + ":" + addr.getPort())) {
                    mkHandler.getContext().close();
                    ret.set(true);
                }
            }
        });
        return ret.get();
    }

    /**
     * Simulation Deploy {@code {"sourceDeviceId", "targetDeviceIds": [...]}}: 원본 장비의 Simulation 전부를 대상 장비마다 만든다.
     * 모두 먼저 검사하고(같은 프로토콜, 이름·태그 겹침, 대상 장비 기준 target·값), 하나라도 걸리면 아무것도 넣지 않는다.
     * 한 트랜잭션으로 넣고 시작·색인은 커밋 뒤에 한다. docs/BULK_ATOMICITY_PLAN.md §3
     */
    @RequestMapping(value = "/simulation/deploy", method = RequestMethod.POST)
    public Map<String, Object> deploySimulations(@RequestBody Map<String, Object> body) {
        Object src = body.get("sourceDeviceId");
        if (!(src instanceof Number)) throw new BatchRefusedException("Missing sourceDeviceId.");
        List<Integer> targetIds = new ArrayList<>();
        if (body.get("targetDeviceIds") instanceof List) {
            for (Object o : (List<?>) body.get("targetDeviceIds")) if (o instanceof Number) targetIds.add(((Number) o).intValue());
        }
        if (targetIds.isEmpty()) throw new BatchRefusedException("Choose devices to deploy to.");
        Device source = deviceOf(((Number) src).intValue());
        List<Simulation> sims = simulationService.selectSimulationsByDeviceId(source.getId());
        List<String> problems = new ArrayList<>();
        List<Device> targets = new ArrayList<>();
        for (Integer id : targetIds) {
            Device d = deviceService.getDevice(id);
            if (d == null) problems.add("Device " + id + " does not exist.");
            else targets.add(d);
        }
        for (Device target : targets) problems.addAll(deployProblems(source, sims, target));
        BatchRefusedException.throwIfAny(problems);
        return allOrNothing.run(() -> {
            List<Map<String, Object>> created = new ArrayList<>();
            for (Device target : targets) created.addAll(deploySimulationsTo(sims, target));
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("created", created);
            return out;
        });
    }

    /** 원본의 Simulation 들을 target 장비에 만들 수 있는가. 문제마다 "대상 ← 이름: 문구" */
    private List<String> deployProblems(Device source, List<Simulation> sims, Device target) {
        List<String> out = new ArrayList<>();
        if (target.getId() != null && target.getId().equals(source.getId())) {
            out.add(target.getName() + ": A device cannot deploy to itself.");
            return out;
        }
        if (target.getProtocol() != source.getProtocol()) {
            out.add(target.getName() + ": Simulations can be deployed only to a device of the same protocol.");
            return out;
        }
        for (Simulation sim : sims) {
            Simulation copy = deployCopy(sim, target);
            String error = simulationService.duplicateNameError(copy, target);
            if (error == null) error = simulationTargetValidator.validate(target, copy);
            if (error == null) error = simulationService.duplicateTagError(copy, target);
            if (error != null) out.add(target.getName() + " ← " + sim.getName() + ": " + error);
        }
        return out;
    }

    private static Simulation deployCopy(Simulation sim, Device target) {
        Simulation copy = sim.clone();
        copy.setDevice(target);
        return copy;
    }

    /** 검사를 마친 Simulation 들을 target 에 넣는다(AllOrNothing 안에서). 시작·색인은 커밋 뒤 */
    private List<Map<String, Object>> deploySimulationsTo(List<Simulation> sims, Device target) {
        List<Map<String, Object>> created = new ArrayList<>();
        int rows = 0;
        for (Simulation sim : sims) {
            Simulation copy = deployCopy(sim, target);
            simulationService.insertSimulation(copy, target);
            Map<String, Object> info = new LinkedHashMap<>();
            info.put("id", copy.getId());
            info.put("name", copy.getName());
            info.put("deviceId", target.getId());
            created.add(info);
            allOrNothing.checkpoint(++rows);
        }
        simulationService.reindexDevice(target.getId());
        return created;
    }

    @RequestMapping(value = "/simulation/updateStaticSimulationValue/{simulation_id}/{value}", method = RequestMethod.POST)
    public ResponseEntity<String> updateSimulation(@PathVariable Integer simulation_id, @PathVariable Double value) {
        Simulation simulation = simulationService.selectSimulation(simulation_id);
        List<SimulationPolicy> policies = simulation.getPolicies();
        if (policies == null || policies.isEmpty()) {
            return new ResponseEntity<>("simulation has no policy", new HttpHeaders(), HttpStatus.BAD_REQUEST);
        }
        policies.get(0).setValue(value);
        String error = quickEditError(simulation);
        if (error != null) return ResponseEntity.badRequest().body(error);
        simulationService.updateSimulation(simulation);
        return ResponseEntity.ok("success");
    }

    /**
     * 즉시 값 편집(값·range·SEQUENCE 값)도 편집기와 같은 검사를 거친다 — 값이 Data type 에 담기는지 등.
     * 불러온 엔터티는 detached 라 값을 얹고 저장하지 않아도 DB 에 흘러가지 않는다.
     */
    private String quickEditError(Simulation simulation) {
        Device device = deviceService.getDevice(simulation.getDevice().getId());
        return simulationTargetValidator.validate(device, simulation);
    }

    /**
     * RANDOM / ACCUMULATE 정책의 range 두 값을 즉시 수정한다 (테이블 더블클릭 편집용).
     * 가중 분포(BINS)가 걸린 RANDOM 은 차트를 보며 조정해야 하므로 여기서 막고 editor 로 보낸다.
     * 음수·소수를 다루므로 path 대신 body 로 받는다.
     */
    @RequestMapping(value = "/simulation/updateSimulationRange/{simulation_id}", method = RequestMethod.POST)
    public ResponseEntity<String> updateSimulationRange(@PathVariable Integer simulation_id,
                                                        @RequestBody Map<String, Object> body) {
        Simulation simulation = simulationService.selectSimulation(simulation_id);
        if (simulation == null) {
            return new ResponseEntity<>("simulation id not found: " + simulation_id,
                    new HttpHeaders(), HttpStatus.NOT_FOUND);
        }
        List<SimulationPolicy> policies = simulation.getPolicies();
        if (policies == null || policies.isEmpty()) {
            return new ResponseEntity<>("simulation has no policy", new HttpHeaders(), HttpStatus.BAD_REQUEST);
        }
        SimulationPolicy p = policies.get(0);
        Policy policy = p.getPolicy();
        if (policy != Policy.RANDOM && policy != Policy.ACCUMULATE) {
            return new ResponseEntity<>("range edit applies to RANDOM or ACCUMULATE only",
                    new HttpHeaders(), HttpStatus.BAD_REQUEST);
        }
        if (hasWeightedDistribution(p)) {
            return new ResponseEntity<>("Weighted distribution must be edited in the simulation editor.",
                    new HttpHeaders(), HttpStatus.BAD_REQUEST);
        }

        Double low = num(body.get("low"));
        Double high = num(body.get("high"));
        if (low == null || high == null) {
            return new ResponseEntity<>("low/high must be numeric", new HttpHeaders(), HttpStatus.BAD_REQUEST);
        }
        if (policy == Policy.RANDOM && low > high) {
            return new ResponseEntity<>("low must be <= high", new HttpHeaders(), HttpStatus.BAD_REQUEST);
        }

        // ACCUMULATE 는 초기값(range[0])이 바뀌었을 때만 누적을 리셋한다.
        // 증가분(range[1])만 바꾼 경우는 현재 누적값에서 새 증가분으로 이어가는 게 자연스럽다.
        boolean resetAccumulation = false;
        if (policy == Policy.ACCUMULATE) {
            List<Double> old = p.getRange();
            Double oldLow = (old != null && !old.isEmpty()) ? old.get(0) : null;
            resetAccumulation = (oldLow == null) || (Math.abs(oldLow - low) > 0d);
        }

        p.setRange(Arrays.asList(low, high));
        String error = quickEditError(simulation);
        if (error != null) return ResponseEntity.badRequest().body(error);
        simulationService.updateSimulation(simulation);
        if (resetAccumulation) {
            simulationService.resetAccumulatedValue(simulation_id);
        }
        return new ResponseEntity<>(resetAccumulation ? "success (accumulation reset)" : "success",
                new HttpHeaders(), HttpStatus.OK);
    }

    /** 진행 상태(ACCUMULATE 누적값 / SEQUENCE 인덱스)를 버려 처음부터 다시 시작하게 한다. */
    @RequestMapping(value = "/simulation/resetAccumulation/{simulation_id}", method = RequestMethod.POST)
    public ResponseEntity<String> resetAccumulation(@PathVariable Integer simulation_id) {
        Simulation simulation = simulationService.selectSimulation(simulation_id);
        if (simulation == null) {
            return new ResponseEntity<>("simulation id not found: " + simulation_id,
                    new HttpHeaders(), HttpStatus.NOT_FOUND);
        }
        List<SimulationPolicy> policies = simulation.getPolicies();
        Policy policy = (policies == null || policies.isEmpty()) ? null : policies.get(0).getPolicy();
        if (policy != Policy.ACCUMULATE && policy != Policy.SEQUENCE) {
            return new ResponseEntity<>("reset applies to ACCUMULATE or SEQUENCE only",
                    new HttpHeaders(), HttpStatus.BAD_REQUEST);
        }
        simulationService.resetAccumulatedValue(simulation_id);
        return new ResponseEntity<>("success", new HttpHeaders(), HttpStatus.OK);
    }

    /**
     * SEQUENCE 의 숫자 배열을 즉시 수정한다. 배열이 바뀌면 인덱스를 리셋해 첫 값부터 다시 돈다.
     * body: {"values":[1,2,3]}
     */
    @RequestMapping(value = "/simulation/updateSequenceValues/{simulation_id}", method = RequestMethod.POST)
    public ResponseEntity<String> updateSequenceValues(@PathVariable Integer simulation_id,
                                                       @RequestBody Map<String, Object> body) {
        Simulation simulation = simulationService.selectSimulation(simulation_id);
        if (simulation == null) {
            return new ResponseEntity<>("simulation id not found: " + simulation_id,
                    new HttpHeaders(), HttpStatus.NOT_FOUND);
        }
        List<SimulationPolicy> policies = simulation.getPolicies();
        if (policies == null || policies.isEmpty()) {
            return new ResponseEntity<>("simulation has no policy", new HttpHeaders(), HttpStatus.BAD_REQUEST);
        }
        SimulationPolicy p = policies.get(0);
        if (p.getPolicy() != Policy.SEQUENCE) {
            return new ResponseEntity<>("values edit applies to SEQUENCE only",
                    new HttpHeaders(), HttpStatus.BAD_REQUEST);
        }

        List<Double> parsed = parseNumberList(body.get("values"));
        if (parsed == null) {
            return new ResponseEntity<>("values must be a non-empty array of numbers",
                    new HttpHeaders(), HttpStatus.BAD_REQUEST);
        }

        p.setValue(parsed);
        String error = quickEditError(simulation);
        if (error != null) return ResponseEntity.badRequest().body(error);
        simulationService.updateSimulation(simulation);
        // 배열이 바뀌면 길이/의미가 달라지므로 항상 첫 값부터 다시 시작한다
        simulationService.resetAccumulatedValue(simulation_id);
        return new ResponseEntity<>("success", new HttpHeaders(), HttpStatus.OK);
    }

    /** 숫자 배열로 해석한다. 배열이 아니거나 비어 있거나 숫자가 아닌 원소가 있으면 null. */
    @SuppressWarnings("unchecked")
    private static List<Double> parseNumberList(Object raw) {
        if (!(raw instanceof List)) return null;
        List<Object> list = (List<Object>) raw;
        if (list.isEmpty()) return null;
        List<Double> out = new ArrayList<>(list.size());
        for (Object o : list) {
            Double n = num(o);
            if (n == null) return null;
            out.add(n);
        }
        return out;
    }

    /** pickBinRange 가 가중 분포로 인정하는 조건과 동일하게 판정한다. */
    private static boolean hasWeightedDistribution(SimulationPolicy p) {
        Distribution d = p.getDistribution();
        if (d == null || d.getType() == null || !"BINS".equalsIgnoreCase(d.getType())) return false;
        Integer binCount = d.getBinCount();
        List<Double> weights = d.getWeights();
        return binCount != null && binCount > 0 && weights != null && !weights.isEmpty();
    }

    /**
     * 없는 장비·시뮬레이션·에러를 가리킨 요청. 예전에는 500 과 ERROR 스택이 남았다(이미 지운 장비를 다시 지우는 정리 코드 등)
     */
    @ExceptionHandler({EntityNotFoundException.class})
    public ResponseEntity<String> handleNotFound() {
        return new ResponseEntity<>("Not found. It may have been deleted.", new HttpHeaders(), HttpStatus.NOT_FOUND);
    }

    @ExceptionHandler({SQLException.class})
    public ResponseEntity<String> handleDBError(Exception e) {
        return new ResponseEntity<>("DB Error. " + e.getMessage(), new HttpHeaders(), HttpStatus.INTERNAL_SERVER_ERROR);
    }
}
