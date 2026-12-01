package com.onionsoftware.mk119.commtestsuite.io.opcua;

import com.onionsoftware.mk119.commtestsuite.db.bean.Device;
import org.eclipse.milo.opcua.sdk.server.OpcUaServerConfig;
import org.eclipse.milo.opcua.sdk.server.identity.AnonymousIdentityValidator;
import org.eclipse.milo.opcua.sdk.server.identity.IdentityValidator;
import org.eclipse.milo.opcua.sdk.server.identity.UsernameIdentityValidator;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.security.CertificateManager;
import org.eclipse.milo.opcua.stack.core.security.CertificateStore;
import org.eclipse.milo.opcua.stack.core.security.CertificateValidator;
import org.eclipse.milo.opcua.stack.core.security.DefaultApplicationGroup;
import org.eclipse.milo.opcua.stack.core.security.DefaultCertificateManager;
import org.eclipse.milo.opcua.stack.core.security.DefaultServerCertificateValidator;
import org.eclipse.milo.opcua.stack.core.security.FileBasedCertificateQuarantine;
import org.eclipse.milo.opcua.stack.core.security.FileBasedTrustListManager;
import org.eclipse.milo.opcua.stack.core.security.KeyStoreCertificateStore;
import org.eclipse.milo.opcua.stack.core.security.RsaSha256CertificateFactory;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MessageSecurityMode;
import org.eclipse.milo.opcua.stack.core.types.structured.UserTokenPolicy;
import org.eclipse.milo.opcua.stack.core.util.CertificateUtil;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateBuilder;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 장비 하나의 보안 설정(docs/OPC_UA_SIMULATION_DESIGN.md §11, 3단계).
 * <ul>
 *   <li>엔드포인트 보안: 설정 칸 securityPolicy 하나. None, Basic256Sha256 Sign, Basic256Sha256 SignAndEncrypt.
 *       보안 엔드포인트만 두어도 GetEndpoints 는 None 채널로 받는다(Milo 가 discovery 서비스만 허용한다)</li>
 *   <li>사용자 인증: userName·userPassword 를 두면 UserName 만 받는다(Anonymous 거절). 비밀번호는 서버 인증서로 암호화해 받는다</li>
 *   <li>인증서: 보안 엔드포인트나 사용자 인증이 있을 때만 만든다. 장비마다 자체 서명, 파일은 pki/opcua/&lt;장비 id&gt;/.
 *       SAN 에 applicationUri 와 광고 hostname 을 넣고, 장비 이름·주소가 바뀌어 맞지 않으면 새로 만든다</li>
 *   <li>클라이언트 인증서: clientCertificates 가 accept(기본)면 모두 받고, trustList 면 trusted/certs 에 있는 것만 받는다.
 *       처음 보는 인증서는 rejected/ 에 남는다 — 사람이 trusted/certs 로 옮기면 받는다(폴더를 지켜보다 다시 읽는다)</li>
 * </ul>
 * Basic128Rsa15 는 어느 경우에도 두지 않는다(폐기된 정책).
 */
final class OpcUaSecurity implements AutoCloseable {

    static final String SECURITY_POLICY = "securityPolicy";
    static final String CLIENT_CERTIFICATES = "clientCertificates";
    static final String USER_NAME = "userName";
    static final String USER_PASSWORD = "userPassword";

    /** 시험 장비의 키 저장소 암호. 키는 이 PC 안에서만 쓴다 */
    private static final char[] KEYSTORE_PASSWORD = "cts-opcua".toCharArray();
    private static final NodeId CERT_TYPE = NodeIds.RsaSha256ApplicationCertificateType;

    final SecurityPolicy policy;
    final MessageSecurityMode mode;
    final String userName;
    private final String userPassword;
    final boolean trustListOnly;
    /** 인증서를 둔 폴더. 인증서가 없으면 null */
    final Path dir;
    final CertificateManager certificateManager;
    final X509Certificate certificate;
    private final FileBasedTrustListManager trustList;
    private final KeyStoreCertificateStore store;

    private OpcUaSecurity(SecurityPolicy policy, MessageSecurityMode mode, String userName, String userPassword,
                          boolean trustListOnly, Path dir, CertificateManager certificateManager, X509Certificate certificate,
                          FileBasedTrustListManager trustList, KeyStoreCertificateStore store) {
        this.policy = policy;
        this.mode = mode;
        this.userName = userName;
        this.userPassword = userPassword;
        this.trustListOnly = trustListOnly;
        this.dir = dir;
        this.certificateManager = certificateManager;
        this.certificate = certificate;
        this.trustList = trustList;
        this.store = store;
    }

    /**
     * 장비 설정으로 만든다. 인증서가 필요하면 pkiRoot/&lt;장비 id&gt;/ 에 만들거나 읽는다.
     *
     * @param hostnames 광고 hostname. 인증서 SAN 에 넣는다
     */
    static OpcUaSecurity of(Device device, Path pkiRoot, Collection<String> hostnames) throws Exception {
        String sp = setting(device, SECURITY_POLICY);
        SecurityPolicy policy = SecurityPolicy.None;
        MessageSecurityMode mode = MessageSecurityMode.None;
        if ("Basic256Sha256_Sign".equals(sp)) {
            policy = SecurityPolicy.Basic256Sha256;
            mode = MessageSecurityMode.Sign;
        } else if ("Basic256Sha256_SignAndEncrypt".equals(sp)) {
            policy = SecurityPolicy.Basic256Sha256;
            mode = MessageSecurityMode.SignAndEncrypt;
        }
        String user = setting(device, USER_NAME);
        String password = setting(device, USER_PASSWORD);
        if (user == null || password == null) user = password = null;
        boolean trustListOnly = "trustList".equals(setting(device, CLIENT_CERTIFICATES));

        if (policy == SecurityPolicy.None && user == null) {
            return new OpcUaSecurity(policy, mode, null, null, trustListOnly, null, null, null, null, null);
        }

        Path dir = pkiRoot.resolve(String.valueOf(device.getId()));
        Files.createDirectories(dir);
        FileBasedTrustListManager trustList = FileBasedTrustListManager.createAndInitialize(dir);
        FileBasedCertificateQuarantine quarantine = FileBasedCertificateQuarantine.create(dir.resolve("rejected"));
        KeyStoreCertificateStore store = KeyStoreCertificateStore.createAndInitialize(new KeyStoreCertificateStore.Settings(
                dir.resolve("application.pfx"), () -> KEYSTORE_PASSWORD, alias -> KEYSTORE_PASSWORD));
        String applicationUri = OpcUaIOServer.applicationUriOf(device);
        dropIfStale(store, applicationUri, hostnames);

        CertificateValidator validator = trustListOnly
                ? new DefaultServerCertificateValidator(trustList, quarantine)
                : new AcceptAll(device.getName());
        DefaultApplicationGroup group = DefaultApplicationGroup.createAndInitialize(trustList, store,
                new SelfSigned(device, applicationUri, hostnames), validator);
        X509Certificate certificate = group.getCertificateChain(CERT_TYPE)
                .orElseThrow(() -> new IllegalStateException("no certificate")) [0];
        return new OpcUaSecurity(policy, mode, user, password, trustListOnly, dir,
                new DefaultCertificateManager(quarantine, group), certificate, trustList, store);
    }

    /**
     * 저장된 장비 인증서(공개 인증서만). 장비가 꺼져 있어도 키 저장소에서 읽는다. 아직 없으면 null.
     * 클라이언트 쪽 신뢰 목록에 넣으라고 내려줄 때 쓴다 — 개인키는 내보내지 않는다.
     */
    static X509Certificate storedCertificate(Path pkiRoot, int deviceId) throws Exception {
        Path pfx = pkiRoot.resolve(String.valueOf(deviceId)).resolve("application.pfx");
        if (!Files.isRegularFile(pfx)) return null;
        java.security.KeyStore ks = java.security.KeyStore.getInstance("PKCS12");
        try (java.io.InputStream in = Files.newInputStream(pfx)) {
            ks.load(in, KEYSTORE_PASSWORD);
        }
        java.security.cert.Certificate c = ks.getCertificate(KEYSTORE_ALIAS);
        return c instanceof X509Certificate ? (X509Certificate) c : null;
    }

    /** Milo KeyStoreCertificateStore 가 RsaSha256 응용 인증서에 쓰는 별칭 */
    static final String KEYSTORE_ALIAS = "server-rsa-sha256";

    /** 장비 이름(applicationUri)이나 광고 주소가 바뀌어 저장된 인증서의 SAN 과 맞지 않으면 지운다. 새로 만든다 */
    private static void dropIfStale(KeyStoreCertificateStore store, String applicationUri, Collection<String> hostnames) throws Exception {
        if (!store.contains(CERT_TYPE)) return;
        CertificateStore.Entry entry = store.get(CERT_TYPE);
        X509Certificate cert = entry == null || entry.certificateChain.length == 0 ? null : entry.certificateChain[0];
        boolean ok = cert != null && applicationUri.equals(CertificateUtil.getSanUri(cert).orElse(null));
        if (ok) {
            List<String> names = new ArrayList<>(CertificateUtil.getSanDnsNames(cert));
            names.addAll(CertificateUtil.getSanIpAddresses(cert));
            ok = names.containsAll(hostnames);
            try {
                cert.checkValidity();
            } catch (Exception e) {
                ok = false;
            }
        }
        if (!ok) {
            store.remove(CERT_TYPE);
            LoggerFactory.getLogger("io").info("OPC UA certificate for {} is out of date (name, address or validity). Creating a new one.", applicationUri);
        }
    }

    UserTokenPolicy tokenPolicy() {
        return userName != null ? OpcUaServerConfig.USER_TOKEN_POLICY_USERNAME : OpcUaServerConfig.USER_TOKEN_POLICY_ANONYMOUS;
    }

    IdentityValidator identityValidator() {
        if (userName == null) return AnonymousIdentityValidator.INSTANCE;
        String u = userName, p = userPassword;
        return new UsernameIdentityValidator(c -> u.equals(c.getUsername()) && p.equals(c.getPassword()));
    }

    @Override
    public void close() {
        try {
            if (trustList != null) trustList.close();
        } catch (Exception e) {
            LoggerFactory.getLogger("io").debug("Trust list close failed.", e);
        }
        try {
            if (store != null) store.close();
        } catch (Exception e) {
            LoggerFactory.getLogger("io").debug("Certificate store close failed.", e);
        }
    }

    private static String setting(Device device, String key) {
        Map<Object, Object> cs = device.getCommunicationSettings();
        Object v = cs == null ? null : cs.get(key);
        String s = v == null ? null : v.toString().trim();
        return s == null || s.isEmpty() ? null : s;
    }

    /** 장비마다 자체 서명 인증서. SAN 에 applicationUri 와 광고 hostname(IP 는 IP, 그 밖은 DNS) */
    private static final class SelfSigned extends RsaSha256CertificateFactory {
        private final Device device;
        private final String applicationUri;
        private final Collection<String> hostnames;

        SelfSigned(Device device, String applicationUri, Collection<String> hostnames) {
            this.device = device;
            this.applicationUri = applicationUri;
            this.hostnames = hostnames;
        }

        @Override
        protected X509Certificate[] createRsaSha256CertificateChain(KeyPair keyPair) throws Exception {
            SelfSignedCertificateBuilder b = new SelfSignedCertificateBuilder(keyPair)
                    .setCommonName("CTS " + device.getName())
                    .setOrganization("Onion Software")
                    .setOrganizationalUnit("MK119 CTS")
                    .setApplicationUri(applicationUri);
            for (String h : hostnames) {
                if (h.matches("\\d{1,3}(\\.\\d{1,3}){3}") || h.contains(":")) b.addIpAddress(h);
                else b.addDnsName(h);
            }
            return new X509Certificate[]{b.build()};
        }
    }

    /** 시험 장비용: 클라이언트 인증서를 모두 받는다. 처음 보는 인증서는 한 번 로그를 남긴다 */
    private static final class AcceptAll implements CertificateValidator {
        private final String deviceName;
        private final Set<String> seen = ConcurrentHashMap.newKeySet();

        AcceptAll(String deviceName) {
            this.deviceName = deviceName;
        }

        @Override
        public void validateCertificateChain(List<X509Certificate> chain, String applicationUri, String[] validHostnames) {
            if (chain == null || chain.isEmpty()) return;
            String subject = chain.get(0).getSubjectX500Principal().getName();
            if (seen.add(subject)) {
                LoggerFactory.getLogger("io").info("OPC UA device {} accepted client certificate {} (Client certificates: Accept all).",
                        deviceName, subject);
            }
        }
    }
}
