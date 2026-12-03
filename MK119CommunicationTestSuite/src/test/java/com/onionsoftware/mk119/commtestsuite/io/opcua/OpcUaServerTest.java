package com.onionsoftware.mk119.commtestsuite.io.opcua;

import com.onionsoftware.mk119.commtestsuite.db.bean.Device;
import com.onionsoftware.mk119.commtestsuite.db.bean.Simulation;
import com.onionsoftware.mk119.commtestsuite.db.bean.SimulationPolicy;
import com.onionsoftware.mk119.commtestsuite.db.bean.error.DisconnectError;
import com.onionsoftware.mk119.commtestsuite.db.bean.error.DiscardError;
import com.onionsoftware.mk119.commtestsuite.db.bean.error.GarbageError;
import com.onionsoftware.mk119.commtestsuite.db.bean.error.SystemError;
import com.onionsoftware.mk119.commtestsuite.db.bean.error.TimeoutError;
import com.onionsoftware.mk119.commtestsuite.enums.DataType;
import com.onionsoftware.mk119.commtestsuite.enums.Protocol;
import com.onionsoftware.mk119.commtestsuite.enums.Transport;
import com.onionsoftware.mk119.commtestsuite.io.netty.serverData.OpcUaData;
import com.onionsoftware.mk119.commtestsuite.io.netty.serverData.ServerDataChangeSource;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.sdk.client.subscriptions.OpcUaMonitoredItem;
import org.eclipse.milo.opcua.sdk.client.subscriptions.OpcUaSubscription;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UByte;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UShort;
import org.eclipse.milo.opcua.stack.core.types.enumerated.BrowseDirection;
import org.eclipse.milo.opcua.stack.core.types.enumerated.BrowseResultMask;
import org.eclipse.milo.opcua.stack.core.types.enumerated.NodeClass;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.BrowseDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.BrowsePath;
import org.eclipse.milo.opcua.stack.core.types.structured.BrowseResult;
import org.eclipse.milo.opcua.stack.core.types.structured.HistoryData;
import org.eclipse.milo.opcua.stack.core.types.structured.HistoryReadResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.HistoryReadResult;
import org.eclipse.milo.opcua.stack.core.types.structured.HistoryReadValueId;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadRawModifiedDetails;
import org.eclipse.milo.opcua.stack.core.types.structured.ReferenceDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.RelativePath;
import org.eclipse.milo.opcua.stack.core.types.structured.RelativePathElement;
import org.eclipse.milo.opcua.stack.core.types.structured.WriteValue;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.*;

/**
 * OPC UA 장비를 실제로 띄우고 Milo 클라이언트로 붙어 본다(docs/OPC_UA_SIMULATION_DESIGN.md §12.2).
 * Spring 없이 OpcUaIOServer 를 직접 만든다. 포트는 15970번대를 쓴다(testkit 은 15900번대).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class OpcUaServerTest {

    static final int PORT = 15971;
    static final String URL = "opc.tcp://127.0.0.1:" + PORT + "/cts";

    final OpcUaRuntime runtime = new OpcUaRuntime();
    ThreadPoolTaskScheduler scheduler;
    OpcUaIOServer server;
    OpcUaData data;
    OpcUaClient client;
    final Map<String, Simulation> sims = new HashMap<>();
    int nextSimId = 1;

    @BeforeAll
    void startServer() throws Exception {
        runtime.init();
        scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(2);
        scheduler.initialize();
        add("temp", "ns=2;s=Boiler1.Temperature", DataType.FP64HA, 0);
        add("pressure", "s=Boiler1.Pressure", DataType.FP32DA, 0);
        add("count", "ns=2;i=1001", DataType.SI16BA, 0);
        add("u16", "ns=2;s=U16", DataType.UI16BA, 0);
        add("byte", "ns=2;s=B8", DataType.UI8, 0);
        add("flag", "ns=2;s=Flag", DataType.BINARY, 0);
        add("fixed", "ns=2;s=Fixed", DataType.FP64HA, 1);
        Map<Object, Object> settings = new HashMap<>();
        settings.put("endpointPath", "/cts");
        settings.put("historySize", 10);
        server = start(1, "DEV", PORT, settings, new ArrayList<>(sims.values()));
        data = (OpcUaData) server.getServerData();
        client = connect(URL);
    }

    @AfterAll
    void stopServer() {
        try {
            client.disconnect();
        } catch (Exception ignored) {
        }
        server.stopServer();
        scheduler.shutdown();
    }

    // ── 시험 ──────────────────────────────────────────────────────────

    @Test
    void namespaceIndexIsTwo() {
        assertEquals(2, server.getNamespace().getNamespaceIndex().intValue());
    }

    @Test
    void browseTreeSplitsStringIdsIntoFolders() throws Exception {
        List<String> top = browseNames(NodeIds.ObjectsFolder);
        assertTrue(top.contains("DEV"), "Objects 아래 장비 폴더: " + top);
        NodeId root = new NodeId(2, "DEV/");
        List<String> under = browseNames(root);
        assertTrue(under.containsAll(Arrays.asList("Boiler1", "1001", "U16", "B8", "Flag", "Fixed")), "장비 폴더 아래: " + under);
        assertEquals(Arrays.asList("Temperature", "Pressure"), browseNames(new NodeId(2, "DEV/Boiler1")));
    }

    @Test
    void translateBrowsePathFindsVariable() throws Exception {
        BrowsePath path = new BrowsePath(new NodeId(2, "DEV/Boiler1"), new RelativePath(new RelativePathElement[]{
                new RelativePathElement(NodeIds.HierarchicalReferences, false, true, new QualifiedName(2, "Temperature"))}));
        var res = client.translateBrowsePaths(Collections.singletonList(path));
        assertTrue(res.getResults()[0].getStatusCode().isGood());
        assertEquals(new NodeId(2, "Boiler1.Temperature"), res.getResults()[0].getTargets()[0].getTargetId().toNodeId(client.getNamespaceTable()).orElseThrow());
    }

    @Test
    void readReturnsTypedVariantGoodAndSourceTimestamp() throws Exception {
        long before = System.currentTimeMillis();
        write("temp", 42.5);
        write("pressure", 1.5);
        write("count", -7);
        write("u16", 65535);
        write("byte", 200);
        write("flag", 1);
        DataValue temp = read("ns=2;s=Boiler1.Temperature");
        assertTrue(temp.statusCode().isGood());
        assertEquals(42.5, temp.value().value());
        assertTrue(temp.sourceTime().getJavaTime() >= before - 5, "SourceTimestamp 는 마지막 쓰기 시각");
        assertEquals(1.5f, read("ns=2;s=Boiler1.Pressure").value().value());
        assertEquals((short) -7, read("ns=2;i=1001").value().value());
        assertEquals(UShort.valueOf(65535), read("ns=2;s=U16").value().value());
        assertEquals(UByte.valueOf(200), read("ns=2;s=B8").value().value());
        assertEquals(Boolean.TRUE, read("ns=2;s=Flag").value().value());
    }

    @Test
    void readAttributesOfVariable() throws Exception {
        NodeId id = new NodeId(2, "Boiler1.Temperature");
        assertEquals(NodeIds.Double, readAttr(id, AttributeId.DataType).value().value());
        assertEquals("temp", ((org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText)
                readAttr(id, AttributeId.Description).value().value()).text());
        assertEquals(Boolean.TRUE, readAttr(id, AttributeId.Historizing).value().value());
        UByte access = (UByte) readAttr(new NodeId(2, "Fixed"), AttributeId.AccessLevel).value().value();
        assertEquals(0, access.intValue() & 0x02, "읽기 전용 노드에는 CurrentWrite 가 없다");
    }

    @Test
    void statusErrorQualityReachesTheClientAndExpires() throws Exception {
        // STATUS 에러(§7.4): 값을 쓰고 잠그는 동안 노드가 고른 StatusCode 를 낸다. 시간이 지나면 Good
        write("pressure", 4.5);
        data.applyStatus("s=Boiler1.Pressure", StatusCodes.Uncertain_LastUsableValue, 1);
        DataValue dv = read("ns=2;s=Boiler1.Pressure");
        assertEquals(StatusCodes.Uncertain_LastUsableValue, dv.statusCode().value());
        assertEquals(4.5f, dv.value().value(), "값은 ServerData 그대로");
        assertEquals(java.util.Collections.singletonMap("ns=2;s=Boiler1.Pressure", StatusCodes.Uncertain_LastUsableValue),
                data.liveStatuses());
        Thread.sleep(1100);
        assertTrue(read("ns=2;s=Boiler1.Pressure").statusCode().isGood());
        assertTrue(data.liveStatuses().isEmpty());
    }

    @Test
    void clientWriteChangesServerData() throws Exception {
        StatusCode sc = writeValue("ns=2;s=Boiler1.Temperature", Variant.ofDouble(3.25));
        assertTrue(sc.isGood(), sc.toString());
        assertEquals(3.25, data.value("ns=2;s=Boiler1.Temperature"));
    }

    @Test
    void wrongTypeIsTypeMismatch() throws Exception {
        write("temp", 10);
        StatusCode sc = writeValue("ns=2;s=Boiler1.Temperature", Variant.ofInt32(5));
        assertEquals(StatusCodes.Bad_TypeMismatch, sc.value());
        assertEquals(10.0, data.value("ns=2;s=Boiler1.Temperature"));
    }

    @Test
    void readOnlyNodeRejectsClientWriteButNotApiWrite() throws Exception {
        write("fixed", 1);
        StatusCode sc = writeValue("ns=2;s=Fixed", Variant.ofDouble(9));
        assertEquals(StatusCodes.Bad_NotWritable, sc.value());
        assertEquals(1.0, data.value("ns=2;s=Fixed"));
        // 사람 쪽 쓰기는 읽기 전용과 상관없다(§6.6)
        assertTrue(data.setServerData("ns=2;s=Fixed", 7, DataType.FP64HA, ServerDataChangeSource.API_WRITE, 0));
        assertEquals(7.0, read("ns=2;s=Fixed").value().value());
    }

    @Test
    void lockedNodeAnswersGoodButKeepsValue() throws Exception {
        write("u16", 11);
        data.lock("ns=2;s=U16", 5);
        try {
            StatusCode sc = writeValue("ns=2;s=U16", Variant.ofUInt16(UShort.valueOf(99)));
            assertTrue(sc.isGood(), "잠금은 Good + 로그(§6.6): " + sc);
            assertEquals(11.0, data.value("ns=2;s=U16"));
        } finally {
            data.lock("ns=2;s=U16", 0);
        }
    }

    @Test
    void writingStatusCodeIsNotSupported() throws Exception {
        WriteValue w = new WriteValue(new NodeId(2, "Boiler1.Temperature"), AttributeId.Value.uid(), null,
                new DataValue(Variant.ofDouble(1), new StatusCode(StatusCodes.Bad_SensorFailure)));
        StatusCode sc = client.write(Collections.singletonList(w)).getResults()[0];
        assertEquals(StatusCodes.Bad_WriteNotSupported, sc.value());
    }

    @Test
    void indexRangeOnScalarIsRejected() throws Exception {
        write("temp", 4);
        WriteValue w = new WriteValue(new NodeId(2, "Boiler1.Temperature"), AttributeId.Value.uid(), "0",
                new DataValue(Variant.ofDouble(1)));
        StatusCode sc = client.write(Collections.singletonList(w)).getResults()[0];
        // filter 앞에서 Milo 가 거절한다(스칼라에 범위를 쓸 수 없다)
        assertEquals(StatusCodes.Bad_IndexRangeNoData, sc.value(), CtsApplicationContext.statusName(sc));
        assertEquals(4.0, data.value("ns=2;s=Boiler1.Temperature"));
    }

    @Test
    void subscriptionSamplesServerData() throws Exception {
        List<Object> got = new CopyOnWriteArrayList<>();
        OpcUaSubscription sub = new OpcUaSubscription(client, 100.0);
        sub.create();
        try {
            OpcUaMonitoredItem item = OpcUaMonitoredItem.newDataItem(new NodeId(2, "B8"));
            item.setSamplingInterval(50.0);
            item.setDataValueListener((i, v) -> got.add(v.value().value()));
            sub.addMonitoredItem(item);
            sub.synchronizeMonitoredItems();
            write("byte", 1);
            waitFor(() -> got.contains(UByte.valueOf(1)), 3000);
            write("byte", 2);
            waitFor(() -> got.contains(UByte.valueOf(2)), 3000);
        } finally {
            sub.delete();
        }
        assertTrue(got.containsAll(Arrays.asList(UByte.valueOf(1), UByte.valueOf(2))), got.toString());
    }

    @Test
    void historyReadRawPagesWithContinuationPoint() throws Exception {
        for (int v = 1; v <= 5; v++) {
            write("count", v);
            Thread.sleep(3);
        }
        DateTime start = new DateTime(new java.util.Date(System.currentTimeMillis() - 60_000));
        DateTime end = new DateTime(new java.util.Date(System.currentTimeMillis() + 60_000));
        ReadRawModifiedDetails details = new ReadRawModifiedDetails(false, start, end, uint(2), false);
        List<Object> all = new ArrayList<>();
        ByteString cp = null;
        int pages = 0;
        do {
            HistoryReadResponse res = client.historyRead(details, TimestampsToReturn.Both, false,
                    Collections.singletonList(new HistoryReadValueId(new NodeId(2, uint(1001)), null, QualifiedName.NULL_VALUE, cp)));
            HistoryReadResult r = res.getResults()[0];
            assertTrue(r.getStatusCode().isGood(), r.getStatusCode().toString());
            HistoryData hd = (HistoryData) r.getHistoryData().decode(client.getStaticEncodingContext());
            for (DataValue dv : hd.getDataValues()) all.add(dv.value().value());
            cp = r.getContinuationPoint();
            pages++;
        } while (cp != null && !cp.isNull() && pages < 20);
        List<Object> lastFive = all.subList(Math.max(0, all.size() - 5), all.size());
        assertEquals(Arrays.asList((short) 1, (short) 2, (short) 3, (short) 4, (short) 5), lastFive);
        assertTrue(pages >= 3, "2개씩 끊어 읽었다: " + pages);
    }

    @Test
    void reindexAddsAndRemovesNodes() throws Exception {
        Simulation extra = add("extra", "ns=2;s=Extra.Value", DataType.SI32DA, 0);
        data.indexSimulations(new ArrayList<>(sims.values()));
        write("extra", 123);
        assertEquals(123, read("ns=2;s=Extra.Value").value().value());
        sims.remove("extra");
        data.indexSimulations(new ArrayList<>(sims.values()));
        assertEquals(StatusCodes.Bad_NodeIdUnknown, read("ns=2;s=Extra.Value").statusCode().value());
        assertFalse(browseNames(new NodeId(2, "DEV/")).contains("Extra"), "빈 폴더는 지운다");
        assertNotNull(extra);
    }

    @Test
    void systemErrorsOnServiceResponses() throws Exception {
        Map<Object, Object> settings = new HashMap<>();
        settings.put("historySize", 0);
        Simulation s = sim(900, "v", "ns=2;s=V", DataType.FP64HA, 0);
        OpcUaIOServer srv = start(2, "ERR", PORT + 1, settings, Collections.singletonList(s));
        String url = "opc.tcp://127.0.0.1:" + (PORT + 1) + "/";
        OpcUaClient c = connect(url);
        try {
            ((OpcUaData) srv.getServerData()).setServerData(s, 5, ServerDataChangeSource.VALUE_SIMULATION);
            NodeId v = new NodeId(2, "V");

            // 이력을 끈 장비
            HistoryReadResponse h = c.historyRead(new ReadRawModifiedDetails(false, DateTime.MIN_VALUE, DateTime.now(), uint(0), false),
                    TimestampsToReturn.Both, false, Collections.singletonList(new HistoryReadValueId(v, null, QualifiedName.NULL_VALUE, null)));
            assertEquals(StatusCodes.Bad_HistoryOperationUnsupported, h.getResults()[0].getStatusCode().value());

            // TIMEOUT: 응답이 늦게 온다
            srv.activateSystemError(systemError(new TimeoutError(), 5, e -> ((TimeoutError) e).setDelaySeconds(1)));
            long t0 = System.currentTimeMillis();
            assertEquals(5.0, c.readValue(0, TimestampsToReturn.Both, v).value().value());
            assertTrue(System.currentTimeMillis() - t0 >= 900, "TIMEOUT 은 1초 늦게 답한다");
            srv.deactivateSystemError();

            // DISCARD: 답하지 않는다. 풀면 다시 답한다
            srv.activateSystemError(systemError(new DiscardError(), 30, e -> {
            }));
            assertThrows(Exception.class, () -> c.readValue(0, TimestampsToReturn.Both, v));
            srv.deactivateSystemError();
            assertEquals(0, srv.getTransport().heldCount(), "붙잡아 둔 응답을 정리했다");
            assertEquals(5.0, readEventually(c, v));

            // DISCONNECT: 포트가 닫힌다. 풀면 다시 붙는다
            srv.activateSystemError(systemError(new DisconnectError(), 30, e -> {
            }));
            assertFalse(srv.isListening());
            assertThrows(ConnectException.class, () -> {
                try (Socket sock = new Socket()) {
                    sock.connect(new InetSocketAddress("127.0.0.1", PORT + 1), 1000);
                }
            });
            srv.deactivateSystemError();
            assertTrue(srv.isListening());
            assertEquals(5.0, readEventually(c, v));

            // GARBAGE: 응답 대신 무작위 바이트. 클라이언트가 끊고 다시 붙는다
            srv.activateSystemError(systemError(new GarbageError(), 30, e -> ((GarbageError) e).setLength(64)));
            assertThrows(Exception.class, () -> c.readValue(0, TimestampsToReturn.Both, v));
            srv.deactivateSystemError();
            assertEquals(5.0, readEventually(c, v));
        } finally {
            try {
                c.disconnect();
            } catch (Exception ignored) {
            }
            srv.stopServer();
        }
    }

    /**
     * 시동 중에 멈춰도 리스닝 소켓이 남지 않는다. 예전에는 시동 중 interrupt 가 Milo bind 의 Netty sync() 만 깨워
     * 바인딩된 소켓이 고아로 남았고, 그 포트로 다시 띄우면 Address already in use 였다.
     * 정지는 요청과 동기다 — stopServer 가 돌아오면 포트가 비어 있다.
     */
    @Test
    void stopDuringStartupLeavesNoListener() throws Exception {
        int port = PORT + 4;
        for (int i = 0; i < 5; i++) {
            Device d = new Device();
            d.setId(200 + i);
            d.setName("RACE-" + i);
            d.setHost("127.0.0.1");
            d.setPort(port);
            d.setProtocol(Protocol.OPC_UA);
            d.setTransport(Transport.TCP);
            d.setEnabled(1);
            d.setCommunicationSettings(new HashMap<>());
            OpcUaIOServer srv = new OpcUaIOServer(d, runtime, null);
            srv.setTaskScheduler(scheduler);
            srv.setServerData(new OpcUaData(OpcUaIOServer.historySizeOf(d)));
            srv.start();
            srv.stopServer();
            assertFalse(srv.isAlive(), "정지가 돌아오면 스레드도 끝났다 (" + i + ")");
            try (java.net.ServerSocket probe = new java.net.ServerSocket()) {
                probe.bind(new InetSocketAddress("127.0.0.1", port));
            } catch (java.net.BindException e) {
                fail("시동 중에 멈춘 서버의 소켓이 포트 " + port + " 를 잡고 있다 (" + i + ")");
            }
        }
        OpcUaIOServer again = start(210, "AGAIN", port, new HashMap<>(), Collections.emptyList());
        again.stopServer();
    }

    @Test
    void maxSessionsLimitsSessions() throws Exception {
        Map<Object, Object> settings = new HashMap<>();
        settings.put("maxSessions", 1);
        OpcUaIOServer srv = start(3, "ONE", PORT + 2, settings, Collections.emptyList());
        String url = "opc.tcp://127.0.0.1:" + (PORT + 2) + "/";
        OpcUaClient first = connect(url);
        try {
            Exception e = assertThrows(Exception.class, () -> connect(url));
            assertTrue(String.valueOf(e.getMessage()).contains("Bad_TooManySessions") || causeHas(e, StatusCodes.Bad_TooManySessions),
                    e.toString());
            assertEquals(1, srv.getMilo().getSessionManager().getAllSessions().size(), "세션 하나");
        } finally {
            first.disconnect();
            srv.stopServer();
        }
    }

    @Test
    void manyConnectionsFromOneAddressAreNotRateLimited() throws Exception {
        List<OpcUaClient> clients = new ArrayList<>();
        try {
            for (int i = 0; i < 8; i++) clients.add(connect(URL));
            assertEquals(8, clients.size());
        } finally {
            for (OpcUaClient c : clients) c.disconnect();
        }
    }

    @Test
    void gatewayMemberNodesFollowTheMemberServerData() throws Exception {
        // 하위 장비: Modbus "Modbus-1" (포트는 열지 않는다. ServerData 만 쓴다)
        Device mb = new Device();
        mb.setId(100);
        mb.setName("Modbus-1");
        mb.setHost("127.0.0.1");
        mb.setPort(1);
        mb.setProtocol(Protocol.MODBUS);
        mb.setTransport(Transport.TCP);
        mb.setEnabled(1);
        mb.setCommunicationSettings(new HashMap<>());
        com.onionsoftware.mk119.commtestsuite.io.netty.IOServer member =
                new com.onionsoftware.mk119.commtestsuite.io.netty.IOServer(mb);
        member.setTaskScheduler(scheduler);
        com.onionsoftware.mk119.commtestsuite.io.netty.serverData.ModbusData md =
                new com.onionsoftware.mk119.commtestsuite.io.netty.serverData.ModbusData(100);
        member.setServerData(md);
        Simulation u32 = sim(200, "u32", "3_0", DataType.UI32CB, 0);
        Simulation f32 = sim(201, "f32", "3_10", DataType.FP32BC, 0);
        Simulation in = sim(202, "in", "4_5", DataType.SI16AB, 0);
        Simulation coil = sim(203, "coil", "1_2", DataType.BINARY, 0);
        List<Simulation> memberSims = Arrays.asList(u32, f32, in, coil);
        for (Simulation x : memberSims) x.setDevice(mb);
        md.indexSimulations(memberSims);
        java.util.concurrent.atomic.AtomicBoolean memberUp = new java.util.concurrent.atomic.AtomicBoolean(true);
        runtime.setServerLookup(id -> id == 100 && memberUp.get() ? member : null);

        OpcUaIOServer gw = start(101, "GW-1", PORT + 3, new HashMap<>(), Collections.emptyList());
        OpcUaClient c = connect("opc.tcp://127.0.0.1:" + (PORT + 3) + "/");
        try {
            runtime.loadMember(gw, mb, memberSims);
            List<String> gwTop = browseNamesOf(c, new NodeId(2, "GW-1/"));
            assertTrue(gwTop.contains("Modbus-1"), "게이트웨이 폴더 아래: " + gwTop + " nodes=" + gw.getNamespace().nodeCount("member:100"));
            assertEquals(Arrays.asList("3_0", "3_10", "4_5", "1_2"), browseNamesOf(c, new NodeId(2, "GW-1/Modbus-1")));

            // 하위 장비 값을 해석된 숫자·노드 타입으로 낸다(바이트 순서는 하위 장비 쪽에서 푼다)
            md.setServerData(u32, 4000000000d, ServerDataChangeSource.VALUE_SIMULATION);
            md.setServerData(f32, 2.5, ServerDataChangeSource.VALUE_SIMULATION);
            md.setServerData(in, -12, ServerDataChangeSource.VALUE_SIMULATION);
            md.setServerData(coil, 1, ServerDataChangeSource.VALUE_SIMULATION);
            NodeId nU32 = new NodeId(2, "Modbus-1.3_0"), nF32 = new NodeId(2, "Modbus-1.3_10"),
                    nIn = new NodeId(2, "Modbus-1.4_5"), nCoil = new NodeId(2, "Modbus-1.1_2");
            DataValue dv = c.readValue(0, TimestampsToReturn.Both, nU32);
            assertEquals(org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger.valueOf(4000000000L), dv.value().value());
            assertTrue(dv.sourceTime().getJavaTime() > 0, "하위 장비 변경 리스너가 SourceTimestamp 를 남긴다");
            assertEquals(2.5f, c.readValue(0, TimestampsToReturn.Both, nF32).value().value());
            assertEquals((short) -12, c.readValue(0, TimestampsToReturn.Both, nIn).value().value());
            assertEquals(Boolean.TRUE, c.readValue(0, TimestampsToReturn.Both, nCoil).value().value());

            // 게이트웨이로 쓴 값이 하위 장비 ServerData 에 들어간다
            StatusCode w = c.writeValues(Collections.singletonList(nU32),
                    Collections.singletonList(new DataValue(Variant.ofUInt32(uint(123456789))))).get(0);
            assertTrue(w.isGood(), w.toString());
            assertEquals(123456789d, md.readTyped("3_0", DataType.UI32CB));
            // Input Register(FC4)는 Modbus 로 쓸 수 없다 → 읽기 전용
            assertEquals(StatusCodes.Bad_NotWritable, c.writeValues(Collections.singletonList(nIn),
                    Collections.singletonList(new DataValue(Variant.ofInt16((short) 1)))).get(0).value());
            // 하위 장비의 잠금에 막히면 Good 이고 값은 그대로
            md.lock("3_10", 5);
            assertTrue(c.writeValues(Collections.singletonList(nF32),
                    Collections.singletonList(new DataValue(Variant.ofFloat(9f)))).get(0).isGood());
            assertEquals(2.5, md.readTyped("3_10", DataType.FP32BC));
            md.lock("3_10", 0);

            // 하위 장비 System Error → Bad_CommunicationError(마지막 값), 풀면 Good
            member.activateSystemError(systemError(new DiscardError(), 30, e -> {
            }));
            DataValue err = c.readValue(0, TimestampsToReturn.Both, nCoil);
            assertEquals(StatusCodes.Bad_CommunicationError, err.statusCode().value());
            assertEquals(Boolean.TRUE, err.value().value());
            member.deactivateSystemError();
            assertTrue(c.readValue(0, TimestampsToReturn.Both, nCoil).statusCode().isGood());

            // 하위 장비가 꺼짐 → Bad_NoCommunication
            memberUp.set(false);
            assertEquals(StatusCodes.Bad_NoCommunication, c.readValue(0, TimestampsToReturn.Both, nCoil).statusCode().value());
            memberUp.set(true);

            // 하위 장비를 지움 → 노드는 남고 Bad_ConfigurationError(읽기·쓰기)
            runtime.onDeviceDeleted(100);
            assertEquals(StatusCodes.Bad_ConfigurationError, c.readValue(0, TimestampsToReturn.Both, nU32).statusCode().value());
            assertEquals(StatusCodes.Bad_ConfigurationError, c.writeValues(Collections.singletonList(nU32),
                    Collections.singletonList(new DataValue(Variant.ofUInt32(uint(1))))).get(0).value());
        } finally {
            try {
                c.disconnect();
            } catch (Exception ignored) {
            }
            gw.stopServer();
            runtime.setServerLookup(null);
        }
    }

    // ── 도우미 ─────────────────────────────────────────────────────────

    Simulation add(String name, String target, DataType dt, int readOnly) {
        Simulation s = sim(nextSimId++, name, target, dt, readOnly);
        sims.put(name, s);
        return s;
    }

    static Simulation sim(int id, String name, String target, DataType dt, int readOnly) {
        Simulation s = new Simulation();
        s.setId(id);
        s.setName(name);
        s.setTarget(target);
        SimulationPolicy p = new SimulationPolicy();
        p.setData_type(dt);
        s.setPolicies(Collections.singletonList(p));
        s.setReadOnly(readOnly);
        s.setEnabled(1);
        return s;
    }

    OpcUaIOServer start(int id, String name, int port, Map<Object, Object> settings, List<Simulation> list) throws Exception {
        Device d = new Device();
        d.setId(id);
        d.setName(name);
        d.setHost("127.0.0.1");
        d.setPort(port);
        d.setProtocol(Protocol.OPC_UA);
        d.setTransport(Transport.TCP);
        d.setEnabled(1);
        d.setCommunicationSettings(settings);
        for (Simulation s : list) s.setDevice(d);
        OpcUaIOServer srv = new OpcUaIOServer(d, runtime, null);
        srv.setTaskScheduler(scheduler);
        srv.setServerData(new OpcUaData(OpcUaIOServer.historySizeOf(d)));
        srv.getServerData().indexSimulations(list);
        srv.start();
        waitFor(srv::isListening, 10_000);
        assertTrue(srv.isListening(), "서버가 떴다: " + srv.getBindError());
        return srv;
    }

    static OpcUaClient connect(String url) throws Exception {
        OpcUaClient c = OpcUaClient.create(url,
                eps -> eps.stream().filter(e -> SecurityPolicy.None.getUri().equals(e.getSecurityPolicyUri())).findFirst(),
                t -> {
                }, b -> b.setRequestTimeout(uint(1500)));
        c.connect();
        return c;
    }

    void write(String sim, double value) throws Exception {
        assertTrue(data.setServerData(sims.get(sim), value, ServerDataChangeSource.VALUE_SIMULATION));
    }

    DataValue read(String target) throws Exception {
        OpcUaNodeIds.Parsed p = OpcUaNodeIds.parse(target);
        NodeId id = p.isString() ? new NodeId(2, p.text) : new NodeId(2, uint(p.number));
        return client.readValue(0, TimestampsToReturn.Both, id);
    }

    DataValue readAttr(NodeId id, AttributeId attr) throws Exception {
        return client.read(0, TimestampsToReturn.Neither, Collections.singletonList(
                new org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId(id, attr.uid(), null, QualifiedName.NULL_VALUE)))
                .getResults()[0];
    }

    StatusCode writeValue(String target, Variant v) throws Exception {
        OpcUaNodeIds.Parsed p = OpcUaNodeIds.parse(target);
        NodeId id = p.isString() ? new NodeId(2, p.text) : new NodeId(2, uint(p.number));
        return client.writeValues(Collections.singletonList(id), Collections.singletonList(new DataValue(v))).get(0);
    }

    List<String> browseNames(NodeId node) throws Exception {
        return browseNamesOf(client, node);
    }

    static List<String> browseNamesOf(OpcUaClient client, NodeId node) throws Exception {
        BrowseResult r = client.browse(new BrowseDescription(node, BrowseDirection.Forward, NodeIds.HierarchicalReferences, true,
                uint(NodeClass.Object.getValue() | NodeClass.Variable.getValue()), uint(BrowseResultMask.All.getValue())));
        ReferenceDescription[] refs = r.getReferences() == null ? new ReferenceDescription[0] : r.getReferences();
        return Arrays.stream(refs).map(x -> x.getBrowseName().name()).collect(Collectors.toList());
    }

    static SystemError systemError(SystemError e, int seconds, java.util.function.Consumer<SystemError> setup) {
        e.setDurationSeconds(seconds);
        setup.accept(e);
        return e;
    }

    static Object readEventually(OpcUaClient c, NodeId v) throws Exception {
        Exception last = null;
        for (int i = 0; i < 40; i++) {
            try {
                DataValue dv = c.readValue(0, TimestampsToReturn.Both, v);
                if (dv.statusCode().isGood()) return dv.value().value();
            } catch (Exception e) {
                last = e;
            }
            Thread.sleep(250);
        }
        if (last != null) throw last;
        throw new AssertionError("no good read");
    }

    static boolean causeHas(Throwable e, long code) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof org.eclipse.milo.opcua.stack.core.UaException
                    && ((org.eclipse.milo.opcua.stack.core.UaException) t).getStatusCode().value() == code) return true;
        }
        return false;
    }

    static void waitFor(java.util.function.BooleanSupplier cond, long ms) throws InterruptedException {
        long end = System.currentTimeMillis() + ms;
        while (!cond.getAsBoolean() && System.currentTimeMillis() < end) Thread.sleep(20);
    }
}
