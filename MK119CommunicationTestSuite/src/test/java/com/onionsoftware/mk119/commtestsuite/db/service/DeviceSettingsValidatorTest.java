package com.onionsoftware.mk119.commtestsuite.db.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * device-settings-cases.json 의 사례를 서버 검사로 돌린다. 같은 표를 tools/check-device-settings.sh 가
 * 화면 쪽(js/cts-device-form.js)으로 돌린다 — 둘 다 통과해야 화면과 서버가 같은 말을 한다.
 * 요청 본문처럼 Jackson 으로 읽는다(정수는 Integer, 소수는 Double).
 */
class DeviceSettingsValidatorTest {

    @TestFactory
    Stream<DynamicTest> cases() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        JsonNode root;
        try (InputStream in = getClass().getResourceAsStream("/device-settings-cases.json")) {
            root = mapper.readTree(in);
        }
        List<DynamicTest> tests = new ArrayList<>();
        for (JsonNode c : root.get("cases")) {
            String name = c.get("name").asText();
            String protocol = c.get("protocol").asText();
            Object cs = mapper.convertValue(c.get("cs"), Object.class);
            List<String> expect = new ArrayList<>();
            c.get("expect").forEach(e -> expect.add(e.asText()));
            tests.add(DynamicTest.dynamicTest(name, () ->
                    assertEquals(expect, DeviceSettingsValidator.problems(protocol, cs), name)));
        }
        // 게이트웨이 하위 장비(OPC UA 설계 §10.4)
        for (JsonNode c : root.get("memberCases")) {
            String name = "members: " + c.get("name").asText();
            String protocol = c.get("protocol").asText();
            Integer selfId = c.get("selfId").isNull() ? null : c.get("selfId").asInt();
            List<?> ids = mapper.convertValue(c.get("ids"), List.class);
            java.util.Map<Integer, DeviceSettingsValidator.MemberInfo> devices = new java.util.HashMap<>();
            c.get("devices").fields().forEachRemaining(e -> devices.put(Integer.valueOf(e.getKey()),
                    new DeviceSettingsValidator.MemberInfo(e.getValue().get("name").asText(), e.getValue().get("protocol").asText())));
            List<Integer> previous = new ArrayList<>();
            c.get("previous").forEach(e -> previous.add(e.asInt()));
            String expect = c.get("expect").isNull() ? null : c.get("expect").asText();
            tests.add(DynamicTest.dynamicTest(name, () -> assertEquals(expect,
                    DeviceSettingsValidator.memberProblem(protocol, selfId, ids, devices, previous), name)));
        }
        return tests.stream();
    }
}
