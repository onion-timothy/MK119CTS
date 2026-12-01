package com.onionsoftware.mk119.commtestsuite.io.opcua;

import com.onionsoftware.mk119.commtestsuite.db.bean.Device;
import com.onionsoftware.mk119.commtestsuite.db.service.SimulationTargetValidator;
import com.onionsoftware.mk119.commtestsuite.enums.Protocol;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** OPC UA target 형식(docs/OPC_UA_SIMULATION_DESIGN.md §4.2·§10.2). SimulationTargetValidator 가 같은 문구를 낸다 */
class OpcUaNodeIdsTest {

    private final SimulationTargetValidator validator = new SimulationTargetValidator();

    private String check(String target) {
        Device d = new Device();
        d.setProtocol(Protocol.OPC_UA);
        d.setName("UA");
        return validator.validateFormat(d, target, null);
    }

    @Test
    void acceptedForms() {
        assertNull(check("ns=2;s=A.B"));
        assertNull(check("s=A.B"));
        assertNull(check("ns=2;i=7"));
        assertNull(check("ns=2;i=4294967295"));
        assertNull(check("ns=2;s=a;b=c"), "첫 s= 뒤는 모두 식별자");
        assertEquals("a;b=c", OpcUaNodeIds.parse("ns=2;s=a;b=c").text);
    }

    @Test
    void namespaceMustBeTwo() {
        String m = "OPC UA target must be in namespace 2 (e.g. \"ns=2;s=Tag1\").";
        assertEquals(m, check("ns=3;s=A"));
        assertEquals(m, check("ns=0;i=85"));
    }

    @Test
    void numericIdentifierRange() {
        assertEquals("Invalid OPC UA numeric identifier \"abc\". Expected 0..4294967295.", check("ns=2;i=abc"));
        assertEquals("Invalid OPC UA numeric identifier \"4294967296\". Expected 0..4294967295.", check("ns=2;i=4294967296"));
    }

    @Test
    void onlyStringAndNumericIdentifiers() {
        String m = "Only \"s=\" and \"i=\" node ids in namespace 2 are supported.";
        assertEquals(m, check("ns=2;g=09087e75-8e5e-499b-954f-f2a9603db28a"));
        assertEquals(m, check("ns=2;b=M/RbKBsRVkePCePcx24oRA=="));
        assertEquals(m, check("nsu=urn:x;s=A"));
    }

    @Test
    void malformed() {
        assertEquals("Invalid OPC UA node id \"ns=2;s=\". Expected \"ns=2;s=<name>\" or \"ns=2;i=<number>\".", check("ns=2;s="));
        assertEquals("Invalid OPC UA node id \"Tag1\". Expected \"ns=2;s=<name>\" or \"ns=2;i=<number>\".", check("Tag1"));
    }

    @Test
    void browseTreeParts() {
        OpcUaNodeIds.Parsed p = OpcUaNodeIds.parse("ns=2;s=Plant.Boiler1.Temperature");
        assertEquals(java.util.Arrays.asList("Plant", "Boiler1"), CtsNamespace.folderPathOf(p));
        assertEquals("Temperature", CtsNamespace.browseNameOf(p));
        OpcUaNodeIds.Parsed n = OpcUaNodeIds.parse("ns=2;i=1001");
        assertTrue(CtsNamespace.folderPathOf(n).isEmpty());
        assertEquals("1001", CtsNamespace.browseNameOf(n));
    }
}
