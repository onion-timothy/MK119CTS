package com.onionsoftware.mk119.commtestsuite.io.opcua;

import org.eclipse.milo.opcua.sdk.core.AccessLevel;
import org.eclipse.milo.opcua.sdk.core.Reference;
import org.eclipse.milo.opcua.sdk.core.ValueRanks;
import org.eclipse.milo.opcua.sdk.server.ManagedNamespaceWithLifecycle;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.items.DataItem;
import org.eclipse.milo.opcua.sdk.server.items.MonitoredItem;
import org.eclipse.milo.opcua.sdk.server.nodes.UaFolderNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode;
import org.eclipse.milo.opcua.sdk.server.nodes.filters.AttributeFilter;
import org.eclipse.milo.opcua.sdk.server.nodes.filters.AttributeFilterContext;
import org.eclipse.milo.opcua.sdk.server.util.SubscriptionModel;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.HistoryData;
import org.eclipse.milo.opcua.stack.core.types.structured.HistoryReadDetails;
import org.eclipse.milo.opcua.stack.core.types.structured.HistoryReadResult;
import org.eclipse.milo.opcua.stack.core.types.structured.HistoryReadValueId;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadRawModifiedDetails;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;

/**
 * OPC UA 장비 하나의 주소 공간(ns=2). 설계: docs/OPC_UA_SIMULATION_DESIGN.md §4·§6
 * <pre>
 * Objects
 * └─ &lt;장비 이름&gt;                (Folder)
 *    ├─ Boiler1                 (Folder)     ← 자기 노드 ns=2;s=Boiler1.Temperature 를 '.' 로 나눈 폴더
 *    │  └─ Temperature          (Variable)
 *    ├─ 1001                    (Variable)   ← 숫자 식별자는 폴더 없이 바로 아래
 *    └─ Modbus-1                (Folder)     ← 게이트웨이 하위 장비(§4.5)
 *       └─ 3_100                (Variable)   ns=2;s=Modbus-1.3_100
 * </pre>
 * 노드는 묶음(group) 단위로 통째로 맞춘다. 자기 노드가 한 묶음, 하위 장비마다 한 묶음이다.
 * 바뀐 노드만 지우고 다시 만든다 — 그대로인 노드는 구독이 끊기지 않는다.
 * <p>
 * 값은 노드에 두지 않는다. 노드 filter 가 읽을 때마다 {@link NodeBinding} 에 묻는다(§6.2).
 */
public class CtsNamespace extends ManagedNamespaceWithLifecycle {

    /** 노드 하나의 모양과 값의 길 */
    public static final class NodeSpec {
        /** 정규화한 NodeId 문자열(ns=2;s=… / ns=2;i=…) */
        final String target;
        /** 장비 폴더 아래 폴더 경로 */
        final List<String> folders;
        final String browseName;
        final NodeBinding binding;

        public NodeSpec(String target, List<String> folders, String browseName, NodeBinding binding) {
            this.target = target;
            this.folders = folders;
            this.browseName = browseName;
            this.binding = binding;
        }

        /** 다시 만들어야 하는 차이. 값의 길(binding)만 바뀐 것은 노드를 그대로 두고 갈아 끼운다 */
        String shape() {
            return binding.kind() + "|" + binding.writable() + "|" + binding.historizing() + "|"
                    + String.join("\u0001", folders) + "|" + browseName + "|" + binding.description();
        }
    }

    private final SubscriptionModel subscriptionModel;
    private final String deviceName;

    /** 노드 → 값의 길. filter 가 읽는다 */
    private final Map<NodeId, NodeBinding> bindings = new ConcurrentHashMap<>();
    /** 묶음 → (노드 → 모양). 아래는 모두 synchronized(this) 안에서만 만진다 */
    private final Map<String, Map<NodeId, NodeSpec>> groups = new LinkedHashMap<>();
    private final Map<NodeId, UaVariableNode> variables = new HashMap<>();
    /** 폴더 경로("Boiler1/Sub") → 폴더. "" 는 장비 폴더 */
    private final Map<String, UaFolderNode> folders = new HashMap<>();
    /** 폴더 경로 → 그 아래 둔 노드(변수·폴더) 수. 0 이 되면 폴더를 지운다 */
    private final Map<String, Integer> folderUse = new HashMap<>();
    /** 기동 전에 받은 묶음. 기동하며 만든다 */
    private final Map<String, Collection<NodeSpec>> pending = new LinkedHashMap<>();
    private boolean started;

    private final AttributeFilter valueFilter = new ValueFilter();

    public CtsNamespace(OpcUaServer server, String namespaceUri, String deviceName) {
        super(server, namespaceUri);
        this.deviceName = deviceName;
        this.subscriptionModel = new SubscriptionModel(server, this);
        getLifecycleManager().addLifecycle(subscriptionModel);
        getLifecycleManager().addStartupTask(this::onStartup);
    }

    private synchronized void onStartup() {
        UaFolderNode root = new UaFolderNode(getNodeContext(), folderId(""),
                newQualifiedName(deviceName), LocalizedText.english(deviceName));
        getNodeManager().addNode(root);
        root.addReference(new Reference(root.getNodeId(), NodeIds.Organizes, NodeIds.ObjectsFolder.expanded(), false));
        folders.put("", root);
        started = true;
        if (getNamespaceIndex().intValue() != OpcUaNodeIds.NAMESPACE) {
            // namespace URI 를 서버 applicationUri 와 다르게 두면 2 다(§2.5). 다르면 target 의 ns=2 와 어긋난다
            LoggerFactory.getLogger("io").error("OPC UA device {}: namespace index is {}, not {}. Node ids will not match targets.",
                    deviceName, getNamespaceIndex(), OpcUaNodeIds.NAMESPACE);
        }
        for (Map.Entry<String, Collection<NodeSpec>> e : pending.entrySet()) applyNow(e.getKey(), e.getValue());
        pending.clear();
    }

    /**
     * 묶음의 노드를 specs 로 맞춘다. 서버가 뜨기 전이면 들고 있다가 뜰 때 만든다.
     */
    public synchronized void apply(String group, Collection<NodeSpec> specs) {
        if (!started) {
            pending.put(group, new ArrayList<>(specs));
            return;
        }
        applyNow(group, specs);
    }

    /** 묶음을 통째로 지운다 */
    public synchronized void remove(String group) {
        apply(group, Collections.emptyList());
        groups.remove(group);
        pending.remove(group);
    }

    /** 묶음의 지금 노드 수(시험·로그용) */
    public synchronized int nodeCount(String group) {
        Map<NodeId, NodeSpec> g = groups.get(group);
        return g == null ? 0 : g.size();
    }

    private void applyNow(String group, Collection<NodeSpec> specs) {
        Map<NodeId, NodeSpec> current = groups.computeIfAbsent(group, k -> new LinkedHashMap<>());
        Map<NodeId, NodeSpec> desired = new LinkedHashMap<>();
        for (NodeSpec s : specs) {
            NodeId id = nodeIdOf(s.target);
            if (id == null) continue;
            if (desired.containsKey(id) || ownedByOtherGroup(group, id)) continue;   // 같은 노드는 하나만
            desired.put(id, s);
        }
        // 없어졌거나 모양이 바뀐 노드를 지운다
        for (Map.Entry<NodeId, NodeSpec> e : new ArrayList<>(current.entrySet())) {
            NodeSpec want = desired.get(e.getKey());
            if (want == null || !want.shape().equals(e.getValue().shape())) {
                deleteVariable(e.getKey(), e.getValue());
                current.remove(e.getKey());
            }
        }
        // 새 노드를 만들고, 그대로인 노드는 값의 길만 갈아 끼운다
        for (Map.Entry<NodeId, NodeSpec> e : desired.entrySet()) {
            bindings.put(e.getKey(), e.getValue().binding);
            if (!current.containsKey(e.getKey())) createVariable(e.getKey(), e.getValue());
            current.put(e.getKey(), e.getValue());
        }
    }

    private boolean ownedByOtherGroup(String group, NodeId id) {
        for (Map.Entry<String, Map<NodeId, NodeSpec>> g : groups.entrySet()) {
            if (!g.getKey().equals(group) && g.getValue().containsKey(id)) return true;
        }
        return false;
    }

    private void createVariable(NodeId id, NodeSpec spec) {
        NodeBinding b = spec.binding;
        Set<AccessLevel> levels = EnumSet.of(AccessLevel.CurrentRead);
        if (b.writable()) levels.add(AccessLevel.CurrentWrite);
        if (b.historizing()) levels.add(AccessLevel.HistoryRead);
        UaVariableNode node = new UaVariableNode.UaVariableNodeBuilder(getNodeContext())
                .setNodeId(id)
                .setAccessLevel(AccessLevel.toValue(levels))
                .setUserAccessLevel(AccessLevel.toValue(levels))
                .setBrowseName(newQualifiedName(spec.browseName))
                .setDisplayName(LocalizedText.english(spec.browseName))
                .setDescription(LocalizedText.english(b.description()))
                .setDataType(b.kind().dataTypeId)
                .setTypeDefinition(NodeIds.BaseDataVariableType)
                .setValueRank(ValueRanks.Scalar)
                .setMinimumSamplingInterval(0.0)
                .setHistorizing(b.historizing())
                .build();
        node.setValue(new DataValue(OpcUaTypes.toVariant(b.kind(), 0)));
        node.getFilterChain().addLast(valueFilter);
        getNodeManager().addNode(node);
        String path = String.join("/", spec.folders);
        folderOf(spec.folders).addOrganizes(node);
        folderUse.merge(path, 1, Integer::sum);
        variables.put(id, node);
    }

    private void deleteVariable(NodeId id, NodeSpec spec) {
        bindings.remove(id);
        UaVariableNode node = variables.remove(id);
        if (node != null) node.delete();       // 폴더의 Organizes 참조도 같이 지워진다
        releaseFolder(spec.folders);
    }

    /** 폴더 경로의 폴더. 없으면 위에서부터 만든다 */
    private UaFolderNode folderOf(List<String> segments) {
        String path = "";
        UaFolderNode parent = folders.get("");
        for (String seg : segments) {
            String child = path.isEmpty() ? seg : path + "/" + seg;
            UaFolderNode f = folders.get(child);
            if (f == null) {
                f = new UaFolderNode(getNodeContext(), folderId(child), newQualifiedName(seg), LocalizedText.english(seg));
                getNodeManager().addNode(f);
                parent.addOrganizes(f);
                folders.put(child, f);
                folderUse.merge(path, 1, Integer::sum);
            }
            parent = f;
            path = child;
        }
        return parent;
    }

    /** 노드 하나가 빠졌다. 빈 폴더는 위로 올라가며 지운다 */
    private void releaseFolder(List<String> segments) {
        List<String> segs = new ArrayList<>(segments);
        while (!segs.isEmpty()) {
            String path = String.join("/", segs);
            int left = folderUse.merge(path, -1, Integer::sum);
            if (left > 0) return;
            folderUse.remove(path);
            UaFolderNode f = folders.remove(path);
            if (f != null) f.delete();
            segs.remove(segs.size() - 1);
        }
        folderUse.merge("", -1, Integer::sum);
    }

    /** 폴더 NodeId. Variable 과 겹치지 않게 "&lt;장비 이름&gt;/경로" 로 둔다(§4.4) */
    private NodeId folderId(String path) {
        return newNodeId(deviceName + "/" + path);
    }

    /** 정규화한 target 의 NodeId. 형식이 틀렸으면 null */
    NodeId nodeIdOf(String target) {
        OpcUaNodeIds.Parsed p = OpcUaNodeIds.parse(target);
        if (p.error != null) return null;
        return p.isString() ? newNodeId(p.text) : newNodeId(uint(p.number));
    }

    /** 값의 길. 시험용 */
    public NodeBinding bindingOf(String target) {
        NodeId id = nodeIdOf(OpcUaNodeIds.canonical(target));
        return id == null ? null : bindings.get(id);
    }

    // ── 값: 읽을 때마다 binding 에 묻는다 ───────────────────────────────

    private final class ValueFilter implements AttributeFilter {
        @Override
        public Object getAttribute(AttributeFilterContext ctx, AttributeId attributeId) {
            if (attributeId == AttributeId.Value) {
                NodeBinding b = bindings.get(ctx.getNode().getNodeId());
                if (b != null) {
                    try {
                        return b.read();
                    } catch (RuntimeException e) {
                        LoggerFactory.getLogger("io").warn("OPC UA read failed on device {} node {}.", deviceName, ctx.getNode().getNodeId(), e);
                        return new DataValue(new StatusCode(StatusCodes.Bad_InternalError));
                    }
                }
            }
            return ctx.getAttribute(attributeId);
        }

        @Override
        public void writeAttribute(AttributeFilterContext ctx, AttributeId attributeId, Object value) throws UaException {
            // 세션이 없는 쓰기는 서버 안쪽(노드를 만들 때 초기값 등)이다
            if (attributeId != AttributeId.Value || ctx.getSession().isEmpty()) {
                ctx.writeAttribute(attributeId, value);
                return;
            }
            NodeBinding b = bindings.get(ctx.getNode().getNodeId());
            if (b == null) throw new UaException(StatusCodes.Bad_NodeIdUnknown);
            DataValue dv = (DataValue) value;
            StatusCode result = b.write(dv.value(), dv.statusCode());
            if (result != null && !result.isGood()) throw new UaException(result);
        }
    }

    // ── 이력 (HistoryRead raw, §6.7) ──────────────────────────────────

    @Override
    public List<HistoryReadResult> historyRead(HistoryReadContext context, HistoryReadDetails details,
                                               TimestampsToReturn timestamps, List<HistoryReadValueId> readValueIds) {
        List<HistoryReadResult> out = new ArrayList<>(readValueIds.size());
        if (!(details instanceof ReadRawModifiedDetails)
                || Boolean.TRUE.equals(((ReadRawModifiedDetails) details).getIsReadModified())) {
            for (int i = 0; i < readValueIds.size(); i++) out.add(fail(StatusCodes.Bad_HistoryOperationUnsupported));
            return out;
        }
        ReadRawModifiedDetails raw = (ReadRawModifiedDetails) details;
        Long start = millisOf(raw.getStartTime());
        Long end = millisOf(raw.getEndTime());
        int max = raw.getNumValuesPerNode() == null ? 0 : (int) Math.min(Integer.MAX_VALUE, raw.getNumValuesPerNode().longValue());
        boolean bounds = Boolean.TRUE.equals(raw.getReturnBounds());
        for (HistoryReadValueId id : readValueIds) {
            out.add(readRaw(context, id, start, end, max, bounds));
        }
        return out;
    }

    private HistoryReadResult readRaw(HistoryReadContext context, HistoryReadValueId id, Long start, Long end,
                                      int max, boolean bounds) {
        NodeBinding b = bindings.get(id.getNodeId());
        if (b == null) return fail(StatusCodes.Bad_NodeIdUnknown);
        if (!b.historizing()) return fail(StatusCodes.Bad_HistoryOperationUnsupported);
        // 시작·끝·개수 셋 중 둘은 있어야 한다(Part 11 6.4.3)
        if ((start == null && end == null) || ((start == null || end == null) && max == 0)) {
            return fail(StatusCodes.Bad_InvalidTimestampArgument);
        }
        long resume = -1;
        ByteString cp = id.getContinuationPoint();
        if (cp != null && !cp.isNull() && cp.length() > 0) {
            byte[] bytes = cp.bytesOrEmpty();
            if (bytes.length != Long.BYTES) return fail(StatusCodes.Bad_ContinuationPointInvalid);
            resume = ByteBuffer.wrap(bytes).getLong();
        }
        // 방향: start ≤ end 나 start 만 있으면 순방향, start > end 나 end 만 있으면 역방향(Part 11 6.4.3.2)
        boolean forward = start != null && (end == null || start <= end);
        Long lower = forward ? start : end;
        Long upper = forward ? end : (start != null ? start : end);
        if (!forward && start == null) lower = null;
        HistoryBuffer buffer = b.history();
        HistoryBuffer.Page page = buffer == null
                ? new HistoryBuffer.Page(Collections.emptyList(), -1)
                : buffer.read(lower, upper, forward, max, bounds, resume);
        List<DataValue> values = new ArrayList<>(page.samples.size());
        for (HistoryBuffer.Sample s : page.samples) {
            DateTime t = new DateTime(new java.util.Date(s.time));
            values.add(new DataValue(OpcUaTypes.toVariant(b.kind(), s.value), new StatusCode(s.status), t, t));
        }
        ByteString next = page.next >= 0
                ? ByteString.of(ByteBuffer.allocate(Long.BYTES).putLong(page.next).array()) : null;
        long status = values.isEmpty() && next == null ? StatusCodes.Good_NoData : StatusCodes.Good;
        ExtensionObject data = ExtensionObject.encode(getServer().getStaticEncodingContext(),
                new HistoryData(values.toArray(new DataValue[0])));
        return new HistoryReadResult(new StatusCode(status), next, data);
    }

    private static HistoryReadResult fail(long code) {
        return new HistoryReadResult(new StatusCode(code), null, null);
    }

    private static Long millisOf(DateTime t) {
        if (t == null || t.isNull()) return null;
        return t.getJavaTime();
    }

    // ── 구독 ────────────────────────────────────────────────────────

    @Override
    public void onDataItemsCreated(List<DataItem> dataItems) {
        subscriptionModel.onDataItemsCreated(dataItems);
    }

    @Override
    public void onDataItemsModified(List<DataItem> dataItems) {
        subscriptionModel.onDataItemsModified(dataItems);
    }

    @Override
    public void onDataItemsDeleted(List<DataItem> dataItems) {
        subscriptionModel.onDataItemsDeleted(dataItems);
    }

    @Override
    public void onMonitoringModeChanged(List<MonitoredItem> monitoredItems) {
        subscriptionModel.onMonitoringModeChanged(monitoredItems);
    }

    /** 폴더 경로 조각. 문자열 식별자를 '.' 으로 나눈 것 중 마지막을 뺀 것(§4.4) */
    public static List<String> folderPathOf(OpcUaNodeIds.Parsed p) {
        if (!p.isString()) return Collections.emptyList();
        String[] parts = p.text.split("\\.", -1);
        List<String> out = new ArrayList<>();
        for (int i = 0; i < parts.length - 1; i++) if (!parts[i].isEmpty()) out.add(parts[i]);
        return out;
    }

    /** BrowseName·DisplayName. 문자열 식별자의 마지막 조각, 숫자 식별자는 그 숫자 */
    public static String browseNameOf(OpcUaNodeIds.Parsed p) {
        if (!p.isString()) return Long.toString(p.number);
        String[] parts = p.text.split("\\.", -1);
        String last = parts[parts.length - 1];
        return last.isEmpty() ? p.text : last;
    }
}
