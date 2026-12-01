package com.onionsoftware.mk119.commtestsuite.io.opcua;

import com.onionsoftware.mk119.commtestsuite.db.bean.Device;
import com.onionsoftware.mk119.commtestsuite.db.bean.Simulation;
import com.onionsoftware.mk119.commtestsuite.db.bean.SimulationPolicy;
import com.onionsoftware.mk119.commtestsuite.enums.DataType;
import com.onionsoftware.mk119.commtestsuite.enums.Protocol;
import com.onionsoftware.mk119.commtestsuite.enums.Transport;
import com.onionsoftware.mk119.commtestsuite.io.netty.serverData.OpcUaData;
import com.onionsoftware.mk119.commtestsuite.io.netty.serverData.ServerDataChangeSource;
import org.eclipse.milo.opcua.sdk.client.DiscoveryClient;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.sdk.client.identity.AnonymousProvider;
import org.eclipse.milo.opcua.sdk.client.identity.IdentityProvider;
import org.eclipse.milo.opcua.sdk.client.identity.UsernameProvider;
import org.eclipse.milo.opcua.stack.core.security.CertificateValidator;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MessageSecurityMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.enumerated.UserTokenType;
import org.eclipse.milo.opcua.stack.core.types.structured.EndpointDescription;
import org.eclipse.milo.opcua.stack.core.util.CertificateUtil;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateBuilder;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 3단계 보안(docs/OPC_UA_SIMULATION_DESIGN.md §11): Basic256Sha256 엔드포인트, UserName 인증, 장비 인증서와 신뢰 목록.
 * Milo 클라이언트가 자기 인증서를 들고 붙는다. 포트는 15975번대.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class OpcUaSecurityTest {

    final OpcUaRuntime runtime = new OpcUaRuntime();
    ThreadPoolTaskScheduler scheduler;
    Path pki;
    KeyPair clientKeys;
    X509Certificate clientCert;

    @BeforeAll
    void setUp() throws Exception {
        runtime.init();
        pki = Files.createTempDirectory("cts-pki");
        runtime.setPkiRoot(pki);
        scheduler = new ThreadPoolTaskScheduler();
        scheduler.initialize();
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(2048);
        clientKeys = g.generateKeyPair();
        clientCert = new SelfSignedCertificateBuilder(clientKeys).setCommonName("CTS test client")
                .setApplicationUri("urn:onionsoftware:cts:test-client").addDnsName("localhost").build();
    }

    @AfterAll
    void tearDown() {
        scheduler.shutdown();
    }

    @Test
    void secureEndpointWithUserName() throws Exception {
        OpcUaIOServer srv = start(201, "SEC", 15975, settings("Basic256Sha256_SignAndEncrypt", "accept", "cts", "secret"));
        String url = "opc.tcp://127.0.0.1:15975/";
        try {
            // GetEndpoints 는 None 채널로 되고, 보안 엔드포인트만 나온다
            List<EndpointDescription> eps = DiscoveryClient.getEndpoints(url).get(5, TimeUnit.SECONDS);
            assertFalse(eps.isEmpty());
            for (EndpointDescription e : eps) {
                assertEquals(SecurityPolicy.Basic256Sha256.getUri(), e.getSecurityPolicyUri());
                assertEquals(MessageSecurityMode.SignAndEncrypt, e.getSecurityMode());
                assertNotNull(e.getServerCertificate().bytes(), "서버 인증서를 싣는다");
                assertEquals(Collections.singletonList(UserTokenType.UserName),
                        Arrays.stream(e.getUserIdentityTokens()).map(t -> t.getTokenType()).collect(Collectors.toList()));
            }
            // 서버 인증서의 SAN: applicationUri 와 광고 주소(특정 IP 에 바인드하면 그 IP)
            X509Certificate serverCert = CertificateUtil.decodeCertificate(eps.get(0).getServerCertificate().bytes());
            assertEquals("urn:onionsoftware:cts:server:SEC", CertificateUtil.getSanUri(serverCert).orElse(null));
            assertTrue(CertificateUtil.getSanIpAddresses(serverCert).contains("127.0.0.1"), CertificateUtil.getSanIpAddresses(serverCert).toString());
            assertTrue(new File(pki.toFile(), "201/application.pfx").exists(), "pki/opcua/<장비 id>/ 에 저장한다");

            // 맞는 사용자 → 읽힌다
            OpcUaClient ok = connect(url, MessageSecurityMode.SignAndEncrypt, new UsernameProvider("cts", "secret"));
            try {
                assertEquals(3.5, ok.readValue(0, TimestampsToReturn.Both, new NodeId(2, "V")).value().value());
            } finally {
                ok.disconnect();
            }
            // 틀린 비밀번호·Anonymous → 거절
            assertThrows(Exception.class, () -> connect(url, MessageSecurityMode.SignAndEncrypt, new UsernameProvider("cts", "nope")));
            assertThrows(Exception.class, () -> connect(url, MessageSecurityMode.SignAndEncrypt, new AnonymousProvider()));
        } finally {
            srv.stopServer();
        }
    }

    @Test
    void trustListOnlyRejectsUntilTheClientCertificateIsTrusted() throws Exception {
        OpcUaIOServer srv = start(202, "TRUST", 15976, settings("Basic256Sha256_Sign", "trustList", null, null));
        String url = "opc.tcp://127.0.0.1:15976/";
        try {
            assertThrows(Exception.class, () -> connect(url, MessageSecurityMode.Sign, new AnonymousProvider()),
                    "처음 보는 클라이언트 인증서는 거절한다");
            File rejected = new File(pki.toFile(), "202/rejected");
            File[] files = rejected.listFiles();
            assertTrue(files != null && files.length == 1, "거절한 인증서는 rejected/ 에 남는다");
            // 사람이 trusted/certs 로 옮기면 받는다(폴더를 지켜보다 다시 읽는다)
            Files.move(files[0].toPath(), new File(pki.toFile(), "202/trusted/certs/" + files[0].getName()).toPath());
            OpcUaClient c = null;
            for (int i = 0; i < 30 && c == null; i++) {
                try {
                    c = connect(url, MessageSecurityMode.Sign, new AnonymousProvider());
                } catch (Exception e) {
                    Thread.sleep(300);
                }
            }
            assertNotNull(c, "신뢰 목록에 넣은 뒤에는 붙는다");
            c.disconnect();
        } finally {
            srv.stopServer();
        }
    }

    @Test
    void certificateIsRenewedWhenTheDeviceNameChanges() throws Exception {
        Device d = device(203, "OLD", 15977, settings("Basic256Sha256_Sign", null, null, null));
        X509Certificate first;
        try (OpcUaSecurity s = OpcUaSecurity.of(d, pki, Collections.singleton("localhost"))) {
            first = s.certificate;
        }
        try (OpcUaSecurity s = OpcUaSecurity.of(d, pki, Collections.singleton("localhost"))) {
            assertEquals(first, s.certificate, "같으면 다시 쓴다");
        }
        // 내려받기는 키 저장소에서 공개 인증서만 읽는다(장비가 꺼져 있어도)
        assertEquals(first, OpcUaSecurity.storedCertificate(pki, 203));
        assertNull(OpcUaSecurity.storedCertificate(pki, 999));
        d.setName("NEW");
        try (OpcUaSecurity s = OpcUaSecurity.of(d, pki, Collections.singleton("localhost"))) {
            assertNotEquals(first, s.certificate);
            assertEquals("urn:onionsoftware:cts:server:NEW", CertificateUtil.getSanUri(s.certificate).orElse(null));
        }
        // None·Anonymous 는 인증서를 만들지 않는다
        Device plain = device(204, "PLAIN", 15978, new HashMap<>());
        try (OpcUaSecurity s = OpcUaSecurity.of(plain, pki, Collections.singleton("localhost"))) {
            assertNull(s.certificate);
            assertFalse(new File(pki.toFile(), "204").exists());
        }
    }

    // ── 도우미 ─────────────────────────────────────────────────────────

    static Map<Object, Object> settings(String policy, String certs, String user, String password) {
        Map<Object, Object> m = new HashMap<>();
        if (policy != null) m.put("securityPolicy", policy);
        if (certs != null) m.put("clientCertificates", certs);
        if (user != null) m.put("userName", user);
        if (password != null) m.put("userPassword", password);
        return m;
    }

    static Device device(int id, String name, int port, Map<Object, Object> settings) {
        Device d = new Device();
        d.setId(id);
        d.setName(name);
        d.setHost("127.0.0.1");
        d.setPort(port);
        d.setProtocol(Protocol.OPC_UA);
        d.setTransport(Transport.TCP);
        d.setEnabled(1);
        d.setCommunicationSettings(settings);
        return d;
    }

    OpcUaIOServer start(int id, String name, int port, Map<Object, Object> settings) throws Exception {
        Device d = device(id, name, port, settings);
        Simulation s = new Simulation();
        s.setId(id * 10);
        s.setName("v");
        s.setTarget("ns=2;s=V");
        SimulationPolicy p = new SimulationPolicy();
        p.setData_type(DataType.FP64HA);
        s.setPolicies(Collections.singletonList(p));
        s.setDevice(d);
        OpcUaIOServer srv = new OpcUaIOServer(d, runtime, null);
        srv.setTaskScheduler(scheduler);
        OpcUaData data = new OpcUaData(0);
        srv.setServerData(data);
        data.indexSimulations(Collections.singletonList(s));
        data.setServerData(s, 3.5, ServerDataChangeSource.VALUE_SIMULATION);
        srv.start();
        OpcUaServerTest.waitFor(srv::isListening, 10_000);
        assertTrue(srv.isListening(), "서버가 떴다: " + srv.getBindError());
        return srv;
    }

    OpcUaClient connect(String url, MessageSecurityMode mode, IdentityProvider identity) throws Exception {
        OpcUaClient c = OpcUaClient.create(url,
                eps -> eps.stream().filter(e -> e.getSecurityMode() == mode).findFirst(),
                t -> {
                },
                b -> b.setApplicationUri("urn:onionsoftware:cts:test-client")
                        .setKeyPair(clientKeys).setCertificate(clientCert).setCertificateChain(new X509Certificate[]{clientCert})
                        .setCertificateValidator(new CertificateValidator.InsecureCertificateValidator())
                        .setIdentityProvider(identity)
                        .setRequestTimeout(uint(3000)));
        try {
            c.connect();
        } catch (Exception e) {
            try {
                c.disconnect();
            } catch (Exception ignored) {
            }
            throw e;
        }
        return c;
    }
}
