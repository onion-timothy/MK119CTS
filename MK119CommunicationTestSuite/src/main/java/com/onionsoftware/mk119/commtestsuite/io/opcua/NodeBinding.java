package com.onionsoftware.mk119.commtestsuite.io.opcua;

import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;

/**
 * Variable 노드 하나의 값이 오가는 길. 노드는 값을 들고 있지 않고 읽을 때마다 이것에 묻는다(§6.2).
 * <ul>
 *   <li>자기 노드: 그 장비의 {@code OpcUaData}(§4.1)</li>
 *   <li>하위 장비 노드: 하위 장비의 {@code ServerData}(§4.5·§6.5)</li>
 * </ul>
 * read 는 Milo 가 모든 OPC UA 장비와 나눠 쓰는 스레드에서 불린다. 막히는 일을 하지 않는다.
 */
public interface NodeBinding {

    /** 노드의 OPC UA 타입 */
    OpcUaTypes.Kind kind();

    /** 클라이언트가 쓸 수 있는지(AccessLevel 의 CurrentWrite). 사람 쪽 쓰기·시뮬레이션과는 상관없다(§6.6) */
    boolean writable();

    /** 노드 설명(Description 속성) */
    String description();

    /** 그 순간 값. Value, StatusCode, SourceTimestamp, ServerTimestamp */
    DataValue read();

    /**
     * 클라이언트 쓰기. AccessLevel·타입 비교는 Milo 가 먼저 했다. 결과 StatusCode 를 돌려준다(§6.6 의 표).
     *
     * @param status 클라이언트가 값과 함께 보낸 StatusCode. Good 이 아니면 받지 않는다
     */
    StatusCode write(Variant value, StatusCode status);

    /** 이력. 이력을 끈 노드면 null */
    HistoryBuffer history();

    /** 이력을 켰는지(Historizing 속성, AccessLevel 의 HistoryRead). 아직 쌓인 것이 없어도 참일 수 있다 */
    boolean historizing();
}
