package com.onionsoftware.mk119.commtestsuite.web;

import com.onionsoftware.mk119.commtestsuite.db.bean.Device;
import com.onionsoftware.mk119.commtestsuite.db.service.DeviceService;
import com.onionsoftware.mk119.commtestsuite.enums.Protocol;
import com.onionsoftware.mk119.commtestsuite.io.opcua.OpcUaRuntime;
import lombok.RequiredArgsConstructor;
import org.eclipse.milo.opcua.stack.core.util.CertificateUtil;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * OPC UA 장비 인증서 내려받기(docs/OPC_UA_SIMULATION_DESIGN.md §11). 클라이언트(MK119·UaExpert·Java cacerts·OS 저장소)의
 * 신뢰 목록에 넣는 용도라 공개 인증서만 준다 — 개인키(application.pfx)는 내보내지 않는다.
 * <pre>
 *   GET /api/devices/{id}/opcua/certificate?format=der|pem   파일(cts-&lt;장비 이름&gt;.der / .pem)
 *   GET /api/devices/{id}/opcua/certificate/info              subject·thumbprint·유효기간·SAN
 * </pre>
 * 인증서는 Security 나 User name 을 둔 장비가 처음 뜰 때 만들어진다. 없으면 404.
 */
@RestController
@RequestMapping("/api/devices/{id}/opcua/certificate")
@RequiredArgsConstructor
public class OpcUaCertificateController {

    private final DeviceService deviceService;
    private final OpcUaRuntime opcUaRuntime;

    @GetMapping
    public ResponseEntity<?> download(@PathVariable Integer id, @RequestParam(defaultValue = "der") String format) throws Exception {
        Device device = deviceService.getDevice(id);
        ResponseEntity<?> problem = check(device);
        if (problem != null) return problem;
        X509Certificate cert = opcUaRuntime.deviceCertificate(id);
        if (cert == null) return missing();
        String base = "cts-" + device.getName().replaceAll("[^A-Za-z0-9._-]", "_");
        byte[] body;
        String filename;
        MediaType type;
        if ("pem".equalsIgnoreCase(format)) {
            body = pem(cert).getBytes(StandardCharsets.US_ASCII);
            filename = base + ".pem";
            type = MediaType.parseMediaType("application/x-pem-file");
        } else if ("der".equalsIgnoreCase(format)) {
            body = cert.getEncoded();
            filename = base + ".der";
            type = MediaType.parseMediaType("application/pkix-cert");
        } else {
            return ResponseEntity.badRequest().body(error("Format must be der or pem."));
        }
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(filename).build().toString())
                .contentType(type)
                .body(body);
    }

    @GetMapping("/info")
    public ResponseEntity<?> info(@PathVariable Integer id) throws Exception {
        Device device = deviceService.getDevice(id);
        ResponseEntity<?> problem = check(device);
        if (problem != null) return problem;
        X509Certificate cert = opcUaRuntime.deviceCertificate(id);
        if (cert == null) return missing();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("subject", cert.getSubjectX500Principal().getName());
        out.put("thumbprint", hex(MessageDigest.getInstance("SHA-1").digest(cert.getEncoded())));
        out.put("notBefore", Instant.ofEpochMilli(cert.getNotBefore().getTime()).toString());
        out.put("notAfter", Instant.ofEpochMilli(cert.getNotAfter().getTime()).toString());
        out.put("applicationUri", CertificateUtil.getSanUri(cert).orElse(null));
        out.put("dnsNames", CertificateUtil.getSanDnsNames(cert));
        out.put("ipAddresses", CertificateUtil.getSanIpAddresses(cert));
        return ResponseEntity.ok(out);
    }

    private static ResponseEntity<?> check(Device device) {
        if (device == null) return ResponseEntity.status(HttpStatus.NOT_FOUND).body(error("Device not found."));
        if (device.getProtocol() != Protocol.OPC_UA) {
            return ResponseEntity.badRequest().body(error("Only OPC UA devices have a device certificate."));
        }
        return null;
    }

    private static ResponseEntity<?> missing() {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(error(
                "No certificate yet. It is created when the device starts with Security or User name set."));
    }

    private static Map<String, Object> error(String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", false);
        m.put("error", message);
        return m;
    }

    /** PEM: Base64 64자 줄 */
    static String pem(X509Certificate cert) throws Exception {
        String b64 = Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(cert.getEncoded());
        return "-----BEGIN CERTIFICATE-----\n" + b64 + "\n-----END CERTIFICATE-----\n";
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format(Locale.ROOT, "%02X", x));
        return sb.toString();
    }
}
