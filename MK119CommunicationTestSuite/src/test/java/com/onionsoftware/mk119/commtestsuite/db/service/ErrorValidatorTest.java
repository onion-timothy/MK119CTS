package com.onionsoftware.mk119.commtestsuite.db.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.onionsoftware.mk119.commtestsuite.enums.ErrorMode;
import com.onionsoftware.mk119.commtestsuite.enums.Protocol;
import com.onionsoftware.mk119.commtestsuite.web.bean.ErrorForm;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import java.io.InputStream;
import java.util.*;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * error-cases.json 의 사례를 서버 검사로 돌린다. 같은 표를 tools/check-error-rules.sh 가
 * 화면 쪽(js/cts-error-rules.js)으로 돌린다 — 둘 다 통과해야 화면과 서버가 같은 말을 한다.
 * 요청 본문처럼 Jackson 으로 읽는다(정수는 Integer, 소수는 Double).
 */
class ErrorValidatorTest {

    @TestFactory
    Stream<DynamicTest> cases() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        JsonNode root;
        try (InputStream in = getClass().getResourceAsStream("/error-cases.json")) {
            root = mapper.readTree(in);
        }
        List<DynamicTest> tests = new ArrayList<>();
        for (JsonNode c : root.get("cases")) {
            String name = c.get("name").asText();
            Protocol protocol = Protocol.valueOf(c.get("protocol").asText());
            Map<Integer, String> sims = new LinkedHashMap<>();
            c.get("simulations").fields().forEachRemaining(e -> sims.put(Integer.valueOf(e.getKey()), e.getValue().asText()));
            ErrorMode existing = c.has("existingMode") ? ErrorMode.valueOf(c.get("existingMode").asText()) : null;
            @SuppressWarnings("unchecked")
            Map<String, Object> row = mapper.convertValue(c.get("row"), Map.class);
            String expect = c.get("expect").isNull() ? null : c.get("expect").asText();
            tests.add(DynamicTest.dynamicTest(name, () -> assertEquals(expect,
                    ErrorValidator.validate(ErrorForm.fromRow(row), new ErrorValidator.Context(protocol, sims, existing)), name)));
        }
        return tests.stream();
    }
}
