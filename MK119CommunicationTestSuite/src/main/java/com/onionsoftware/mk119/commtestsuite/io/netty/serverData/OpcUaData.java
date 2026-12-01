package com.onionsoftware.mk119.commtestsuite.io.netty.serverData;

import com.onionsoftware.mk119.commtestsuite.db.bean.Simulation;
import com.onionsoftware.mk119.commtestsuite.enums.DataType;
import com.onionsoftware.mk119.commtestsuite.io.opcua.HistoryBuffer;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * OPC UA 장비의 값. 정규화한 NodeId(ns=2;s=… / ns=2;i=…) 하나에 숫자 하나다.
 * <p>
 * 노드 값의 저장소는 이것 하나뿐이다. Milo 의 Read·구독 샘플링은 노드 filter 가 여기서 그 순간 값을 꺼내 간다
 * (docs/OPC_UA_SIMULATION_DESIGN.md §6.2). 그래서 화면·잠금·Test Plan 이 보는 값과 클라이언트가 받는 값이 어긋나지 않는다.
 * <p>
 * 노드마다 마지막으로 쓴 시각(SourceTimestamp)과 이력(§6.7)을 같이 든다.
 */
public class OpcUaData extends ServerData {

    private final Map<String, Double> values = new ConcurrentHashMap<>();
    /** 노드에 마지막으로 쓴 시각(epoch ms). 시뮬레이션·API·프로토콜 쓰기 모두 */
    private final Map<String, Long> writtenAt = new ConcurrentHashMap<>();
    private final Map<String, HistoryBuffer> history = new ConcurrentHashMap<>();
    /** 노드당 이력 표본 수. 0 이면 이력을 끈다 */
    private final int historySize;

    /**
     * 노드 집합이 바뀌었을 때 알릴 곳(주소 공간). Milo 서버가 뜨기 전에는 없고, 뜨면서 붙으며 지금 집합을 한 번 받는다.
     */
    private volatile Consumer<List<Simulation>> nodeListener;

    public OpcUaData(int historySize) {
        this.historySize = Math.max(0, historySize);
    }

    public int getHistorySize() {
        return historySize;
    }

    /** ServerData.applySetServerData 가 부른다. target 은 이미 정규화되어 있다 */
    void put(String target, double value) {
        long now = System.currentTimeMillis();
        values.put(target, value);
        writtenAt.put(target, now);
        if (historySize > 0) {
            history.computeIfAbsent(target, k -> new HistoryBuffer(historySize)).add(now, value, statusCodeOf(target));
        }
    }

    /** 노드의 지금 값. 아직 쓴 적이 없으면 null */
    public Double value(String target) {
        return values.get(canonicalTarget(target));
    }

    /** 노드에 마지막으로 쓴 시각(epoch ms). 쓴 적이 없으면 0 */
    public long writtenAt(String target) {
        Long t = writtenAt.get(canonicalTarget(target));
        return t == null ? 0 : t;
    }

    /** 노드의 이력. 이력을 껐거나 아직 쓴 적이 없으면 null */
    public HistoryBuffer historyOf(String target) {
        return history.get(canonicalTarget(target));
    }

    /** 노드의 CTS DataType. 그 노드로 등록된 Simulation 의 첫 정책이 정한다. 없으면 null */
    public DataType dataTypeOf(String target) {
        Simulation s = simulationFor(target);
        if (s == null || s.getPolicies() == null || s.getPolicies().isEmpty()) return null;
        return s.getPolicies().get(0).getData_type();
    }

    /** 색인을 바꾼 뒤 주소 공간에 알린다. 없어진 노드의 값·이력은 버린다 */
    @Override
    public void indexSimulations(List<Simulation> simulations) {
        super.indexSimulations(simulations);
        Set<String> alive = new HashSet<>();
        for (Simulation s : indexedSimulations()) alive.add(canonicalTarget(s.getTarget()));
        values.keySet().retainAll(alive);
        writtenAt.keySet().retainAll(alive);
        history.keySet().retainAll(alive);
        Consumer<List<Simulation>> l = nodeListener;
        if (l != null) l.accept(indexedSimulations());
    }

    /** 주소 공간이 붙는다. 붙는 순간 지금 노드 집합을 한 번 넘긴다 */
    public void setNodeListener(Consumer<List<Simulation>> listener) {
        this.nodeListener = listener;
        if (listener != null) listener.accept(indexedSimulations());
    }

    @Override
    public void resetServerData() {
        values.clear();
        writtenAt.clear();
        history.clear();
    }
}
