# OPC UA 시뮬레이션 — 사전 조사와 설계

> 상태: **1·2단계 구현·커밋(2026-12-01), 3단계(보안) 구현됨(2026-12-01, 미커밋)**. 설계안 2026-11-25, 2026-11-26 Milo 1.1.8 기준으로 개정·게이트웨이 하위 장비 노드 추가·§13 결정 반영.
> §13 은 모두 정했다(2026-11-26, 8·13번은 2026-11-30 수정. 8번의 저장은 에러 스키마 개편으로. 10번 `advertisedHost` 는 2026-11-30 에 두지 않기로 했다).
> 구현하며 설계와 달라진 것과 확인한 것은 §17 에 적는다. 4단계(모델)는 아직이다.
>
> 개정 배경: 운영 런타임이 Java 17·Spring Boot 2.7.18·Netty 4.1.141 로 바뀌었다(3.0.0, `docs/JDK17_NETTY_UPGRADE_PLAN.md`).
> 그래서 Java 8 용 Milo 0.6.16 대신 1.1.8 을 쓴다. 1.1.8 의 동작 일부는 CTS 와 같은 classpath 에서 스파이크로 확인했다(§2.5, 결과는 `logs/upgrade/6-opcua-doc/`).
>
> 요청: OPC UA 서버를 흉내 내는 장비를 만든다. MK119 의 OPC UA 클라이언트가 이 장비를 Browse·Read·Subscribe·Write 한다.
> 다른 프로토콜처럼 시뮬레이션·에러·Test Plan 이 시간에 따라 노드 값과 응답을 바꾼다.

---

## 0. 요약

- 새 프로토콜 `OPC_UA` 를 enum **끝에** 붙인다(DB 코드 10). 기존 `OPC_AGENT` 는 MK OPC Agent 전용 UDP 패킷이라 별개다(§1.1).
- OPC UA 스택은 직접 만들지 않는다. **Eclipse Milo 1.1.8** 서버 SDK(`milo-sdk-server`)를 쓴다(§2.3).
  - 앱과 Milo 가 Netty 4.1.141 하나를 같이 쓴다. Milo 는 Guava 를 자기 안에 숨겨(shaded) 들고 있어 CTS 의 Guava 와 부딪히지 않는다(§2.4).
  - Milo 는 slf4j 2 로 빌드되었고 Boot 2.7 은 slf4j 1.7 이다. Milo 안에서 slf4j 2 API 를 부르는 곳은 한 곳뿐이고 기능에는 영향이 없다(§2.4).
- 장비 하나가 `OpcUaServer` 하나다. 엔드포인트는 `opc.tcp://<host>:<port><path>` 하나다.
- 장비는 지금처럼 `IOServer` 로 다룬다. `IOServer` 를 상속한 `OpcUaIOServer` 가 Netty 부트스트랩 대신 Milo 서버를 띄운다.
  그래서 `ServerData`·잠금·시뮬레이션·Test Plan·대시보드·ServerData 화면이 거의 그대로 동작한다(§3).
- 1단계의 노드는 **Simulation 하나 = Variable 노드 하나**다. EtherNet/IP 의 "태그 = 시뮬레이션, 태그 하나는 타입 하나" 규칙을 그대로 쓴다(§4).
- target 은 OPC UA 표준 NodeId 문자열이다(`ns=2;s=Boiler1.Temperature`, `ns=2;i=1001`).
- **OPC UA 장비는 게이트웨이도 된다.** 새 테이블 `opcua_gateway_members` 에 하위 장비를 넣으면, 그 장비들의 Simulation target 마다 노드가 자동으로 생긴다
  (`ns=2;s=Modbus-1.3_100`). 값은 하위 장비의 `ServerData` 에서 바로 꺼낸다. Kepware 같은 게이트웨이와 같은 모양이고,
  MK119 가 같은 값을 장비 프로토콜과 OPC UA 두 길로 읽어 비교할 수 있다(§4.5, §6.5).
- MK119 클라이언트가 무엇을 쓸지 모르므로 **표준 데이터 접근 서비스는 가능한 한 다 받는다**: Browse·Read·Write·Subscription 에
  TranslateBrowsePaths·RegisterNodes·HistoryRead(raw)까지(§2.7).
- Read·Subscribe 는 Milo 가 노드 값을 읽을 때 `ServerData` 에서 꺼내 간다. 값 저장소는 `ServerData` 하나뿐이다(§6).
- 클라이언트 Write 는 `PROTOCOL_WRITE` 로 들어와 기존 잠금 우선순위와 `applyStopOnControl` 을 그대로 탄다.
- **노드마다 읽기 전용이 있다.** 자기 노드는 Simulation 의 Read only 칸, 하위 장비 노드는 그 장비 프로토콜로 쓸 수 있는가(Modbus FC2·FC4 영역은 읽기 전용)로 정한다.
  읽기 전용 노드 쓰기는 `Bad_NotWritable`, 잠금에 막힌 쓰기는 Good + 로그로 갈린다(§6.6).
- System Error 4종은 응답 바이트가 아니라 **서비스 응답**에 건다. Milo 1.x 가 열어 둔 전송 계층(`OpcServerTransportFactory`)을 감싸서 건다(§7).
- 1단계 보안은 `None` + Anonymous 만 둔다. 서명·암호화·사용자 인증은 3단계다(§11).
- OPC UA 다운 장애(노드 StatusCode Bad/Uncertain, 멈춘 SourceTimestamp)는 2단계에서 새 ErrorMode 로 넣는다(§7.3).

---

## 1. 현황 (코드로 확인한 사실)

### 1.1 `OPC_AGENT` 는 OPC UA 가 아니다

| 항목 | 내용 |
|---|---|
| 요청 | 3바이트. `[header=0][start: u16]` (`ByteBufUtils.parseOPCAgentPacket`) |
| 응답 | `[count: u16][double × count][checksum: u8]`. 한 번에 최대 2000개(`OPCAgentHandler`) |
| 값 | `OPCAgentData.values: double[]`. target 은 숫자 index |
| 전송 | UDP 9999 (`cts-device-form.js`). 편집기 이름은 "MK OPC Agent" |

MK119 와 OPC Agent 사이의 자체 패킷이다. OPC UA 와는 바이트 형식도 개념도 겹치지 않으므로 손대지 않는다.

### 1.2 장비 기동 경로

`DeviceService.startDevice` 는 `Protocol.NETTY_PROTOCOLS` 면 `IOServerInstances.addServerInstance` 로 보낸다.
`IOServerFactory.ioServer(device)`(prototype bean)가 `IOServer` 를 만들고, 프로토콜별 `ServerData` 를 붙인다.

`NETTY_PROTOCOLS` 로 분기하는 곳은 `DeviceService`(기동·정지), `GroupedSimulationJob`, `SimulationErrorJob`, `DashboardController` 다.
`IOServer` 를 찾아 쓰는 곳도 많다. 장비를 `IOServer` 로 두고 `NETTY_PROTOCOLS` 에 넣으면 이 곳들을 고치지 않아도 된다.

| 쓰는 곳 | 가져가는 것 |
|---|---|
| `SimulationService`, `GroupedSimulationJob`, `SimulationErrorJob` | `getServerData()` — 값 쓰기, 색인 |
| `ErrorService`, `ErrorJob` | `activateSystemError`, 에러 통계 |
| `ServerDataWriteService`, `ServerDataWebSocketController`, `ServerDataSessionRegistry` | `getServerData()`, 리스너 |
| `DashboardController` | `getSessions()`, `getLastRxAt()`, `getBindError()`, `isListening()`, `getCreatedAt()` |
| `ApiController` (10곳) | 세션 목록, ServerData |

### 1.3 `IOServer` 가 Netty 에 묶인 부분

- `run()` 이 TCP `ServerBootstrap` 또는 UDP `Bootstrap` 을 직접 만든다. 장비마다 `NioEventLoopGroup` 두 개다.
- `unbindPort()`/`rebindPort()` 는 `private` 이다. DISCONNECT 가 이 둘을 부른다.
- `isListening()` 은 `serverChannel.isActive()` 를 본다.
- `sessions` 는 `constructPipeline` 이 채널마다 넣고 `MkHandler.channelInactive` 가 뺀다.
- System Error(DISCARD·TIMEOUT·GARBAGE·DISCONNECT)는 `MkHandler.transmit()` 이 응답 바이트에 건다.
  "요청 하나 → 응답 바이트 하나" 를 전제하고, TIMEOUT 은 이벤트 루프 스레드에서 `Thread.sleep` 한다.
  장비마다 이벤트 루프가 따로라 지금은 문제가 없다.

### 1.4 태그 이름으로 주소를 쓰는 선례: EtherNet/IP

OPC UA 의 NodeId 와 가장 닮은 것은 EtherNet/IP 태그다. 다음 규칙이 이미 있다.

| 규칙 | 위치 |
|---|---|
| target = 태그 이름. 예전 접두어(`REAL@`)는 뗀다 | `ServerDataCells.canonical`, `EthernetIPTypes.tagOf` |
| 태그의 타입 = 그 태그 Simulation 의 첫 정책 `data_type` | `EthernetIPData.dataTypeOf` |
| 같은 장비에 같은 태그는 한 번만 | `SimulationService.duplicateTagError` |
| 등록된 태그에만 쓴다(Test Plan A4) | `TestPlanValidator` 521행 |
| 태그 타입과 다른 타입으로 쓰지 않는다(A6) | `TestPlanValidator` 529행, `ServerDataWriteService` 141행 |
| 허용 타입 표 | `DataTypeRules.ETHERNET_IP` ↔ `cts-datatypes.js` |

OPC UA 도 노드 하나가 DataType 하나다. 이 규칙들을 `p == ETHERNET_IP` 로 한 번 더 복사하지 않고,
"Simulation 이 곧 주소이고 타입이 하나인 프로토콜" 집합으로 묶는다(§10.1).

### 1.5 값과 잠금

- `ServerData.setServerData` 세 갈래가 모두 `isBlockedByLock` → `applySetServerData` → `fireChangeEvent` 순서다.
- `applySetServerData`·`readValueAt` 은 `instanceof` 분기다. 분기가 없으면 쓰기는 `UnsupportedOperationException` 을 던진다.
- `indexSimulations` 는 Simulation 이 바뀔 때 `SimulationService.reindexDevice` 가 통째로 다시 부른다.
  OPC UA 주소 공간을 다시 만드는 자리로 쓴다(§6.1).

---

## 2. 사전 조사

### 2.1 OPC UA 에서 이 설계가 쓰는 개념

| 개념 | 요점 | CTS 에서 |
|---|---|---|
| 엔드포인트 | `opc.tcp://host:port/path`. IANA 등록 포트 4840. GetEndpoints 가 보안 정책·인증 방식 목록을 준다 | 장비의 host·port + 설정 칸 `endpointPath` |
| NodeId | `ns=<index>;<type>=<id>` 또는 `nsu=<uri>;<type>=<id>`. type 은 `i`(UInt32), `s`(문자열, 대소문자 구분), `g`(GUID), `b`(ByteString) | target. 1단계는 `ns=2` 의 `i`·`s` 만 |
| Namespace | index 0 은 OPC UA 표준, 1 은 서버 로컬. 서버가 등록한 첫 사용자 namespace 가 보통 2 | CTS namespace 는 2 하나 |
| Variable 노드 | Value 속성 = DataValue(Variant 값, StatusCode, SourceTimestamp, ServerTimestamp) | Simulation 하나 |
| 기본 DataType | Boolean 1, SByte 2, Byte 3, Int16 4, UInt16 5, Int32 6, UInt32 7, Int64 8, UInt64 9, Float 10, Double 11, String 12, DateTime 13 … | §5 의 표 |
| StatusCode | 30–31비트가 Good(00)/Uncertain(01)/Bad(10). 노드 값마다 붙는다 | 1단계는 Good 고정. 2단계에서 장애로 바꾼다 |
| SourceTimestamp | 데이터 원천이 붙인다. 값이나 상태가 마지막으로 바뀐 시각이다 | 노드에 마지막으로 쓴 시각 |
| ServerTimestamp | 서버가 값을 받았거나 맞다고 안 시각 | 읽은 시각 |
| Subscription | 클라이언트가 MonitoredItem 을 만든다. 서버는 samplingInterval 마다 값을 보고, 바뀌었으면 publishingInterval 마다 Publish 응답으로 보낸다. 바뀐 것이 없으면 keep-alive | Milo 가 처리. 값만 `ServerData` 에서 준다 |
| DataChangeFilter | trigger 기본값은 StatusValue. deadband 는 None/Absolute/Percent(Percent 는 EURange 가 있는 AnalogItem 만) | Milo 가 처리. 1단계 노드에 EURange 가 없으니 Percent 는 안 걸린다 |
| Write | 클라이언트가 Variant 를 보낸다. 타입이 노드 DataType 과 다르면 `Bad_TypeMismatch` | `PROTOCOL_WRITE` |
| AccessLevel | CurrentRead / CurrentWrite / HistoryRead 비트. Milo 기본은 CurrentRead 뿐. CurrentWrite 가 없으면 Milo 가 Write 를 `Bad_NotWritable` 로 거절한다 | 노드마다 정한다(§6.6) |
| NodeSet2 XML | Part 6 Annex F 의 UANodeSet 스키마. 주소 공간을 주고받는 표준 형식 | 4단계 후보(§14) |

이 설계에 나오는 StatusCode(출처: OPC Foundation `UA-Nodeset/Schema/StatusCode.csv`):

| 이름 | 값 | 이름 | 값 |
|---|---|---|---|
| Bad_CommunicationError | 0x80050000 | Bad_NodeIdUnknown | 0x80340000 |
| Bad_DeviceFailure | 0x808B0000 | Bad_NotWritable | 0x803B0000 |
| Bad_SensorFailure | 0x808C0000 | Bad_UserAccessDenied | 0x801F0000 |
| Bad_ConfigurationError | 0x80890000 | | |
| Bad_OutOfService | 0x808D0000 | Bad_TooManySessions | 0x80560000 |
| Bad_NoCommunication | 0x80310000 | Bad_Timeout | 0x800A0000 |
| Bad_WaitingForInitialData | 0x80320000 | Bad_TypeMismatch | 0x80740000 |
| Uncertain_LastUsableValue | 0x40900000 | Uncertain_NoCommunicationLastUsableValue | 0x408F0000 |

### 2.2 스택을 직접 만들지 않는 이유

다른 프로토콜은 디코더·핸들러를 직접 짰다. OPC UA 는 그렇게 하지 않는다.

- 연결 하나에 계층이 넷이다: UA TCP(Hello/Acknowledge) → SecureChannel(OpenSecureChannel, 토큰 갱신, 청크 조립)
  → Session(CreateSession/ActivateSession) → 서비스(Read·Write·Browse·CreateSubscription·Publish …).
- 요청·응답이 1:1 이 아니다. Publish 는 클라이언트가 미리 여러 개 걸어 두고 서버가 나중에 답한다.
- 바이너리 인코딩(Variant·ExtensionObject·DiagnosticInfo)과 보안(서명·암호화·인증서 검증)을 다 맞춰야 한다.
- 직접 짠 스택이 틀리면 MK119 의 버그처럼 보인다. 시험 장비가 표준에서 벗어나면 안 된다.

### 2.3 Java 서버 스택 후보

| 후보 | Java | 상태 | 판단 |
|---|---|---|---|
| **Eclipse Milo 1.1.8** (`org.eclipse.milo:milo-sdk-server`) | 17+ | 유지보수 중. Maven Central 의 최신 정식판(1.2.0 은 2026-11-10 현재 RC3) | **채택** |
| Eclipse Milo 0.6.16 (`sdk-server`) | 8+ | 2025-04-21 이후 릴리스 없음. 아래 CVE 3건이 고쳐지지 않았다 | 운영이 Java 17 로 바뀌어 고를 까닭이 없다 |
| Prosys OPC UA SDK for Java | 8, 11, 17, 21, 25 | 상용. 개발자당 라이선스, 런타임 비용 없음, 가격 비공개 | Milo 를 못 쓰게 되면 대안 |
| OPC Foundation UA-Java-Legacy | — | 저장소 404, CVE-2023-32787 | 제외 |

**0.6.x 에 남은 CVE** — 1.1.5 이상에서 고쳐졌으므로 1.1.8 에는 해당하지 않는다.

| CVE | 내용 |
|---|---|
| CVE-2026-63252 | 인증 없이 미완성 청크로 메모리 고갈 |
| CVE-2026-63248 | 진단 노드를 권한 없이 읽는다 |
| CVE-2026-60007 | Basic128Rsa15 사용자 토큰 패딩 오라클로 비밀번호 복구 |

그래도 Basic128Rsa15 는 제공하지 않는다(§11). 폐기된 정책이고 MK119 쪽에서 쓸 까닭이 없다.

1.2.0 이 정식으로 나오면 0단계 전에 바꿀지 본다. 1.2.0-RC3 는 Netty 4.1.140 을 쓰므로 Netty 줄은 그대로다.

**라이선스**: EPL-2.0. 링크·상속만 하면 "수정 저작물"이 아니다. 배포할 때 Milo 의 고지를 지우지 않고,
소스가 EPL 로 공개되어 있다는 문장과 얻는 방법을 함께 둔다(jar 안 `META-INF` 와 배포 문서).

### 2.4 Milo 1.1.8 을 넣을 때의 의존성

지금 `build.gradle` 에 `implementation 'org.eclipse.milo:milo-sdk-server:1.1.8'` 한 줄을 더해 `dependencies` 로 확인했다(2026-11-26).

| 의존성 | Milo 가 원하는 것 | 풀린 결과 | 할 일 |
|---|---|---|---|
| Netty | 4.1.138 (`netty-codec`, `netty-handler`). `netty-channel-fsm` 은 4.1.122 | **모두 4.1.141**. `ext['netty.version']` 이 모든 `io.netty` 모듈을 맞춘다. `netty-handler`·`netty-transport-native-unix-common` 이 새로 들어온다 | 없음. Netty 는 앱과 Milo 가 하나를 같이 쓴다 |
| Guava | 자기 jar 안에 숨김(`org.eclipse.milo.shaded.com.google.common`) | CTS 의 32.0.1-jre 그대로 | 없음 |
| BouncyCastle | `bcprov`·`bcpkix`·`bcutil-jdk18on` 1.86 | 그대로 받는다 | 없음 |
| slf4j | 2.0.20 (`netty-channel-fsm`·`strict-machine` 은 2.0.16) | **1.7.36 으로 내려간다**(Boot 2.7 BOM) | 아래 |
| 그 밖 | `netty-channel-fsm` 1.0.2, `strict-machine` 1.0.0, `jspecify` 1.0.1 | 그대로 | 없음 |

- bootJar 는 약 17 MB 늘어난다(BouncyCastle 이 9 MB 남짓).
- Netty 는 이미 4.1.141 이라 Milo 를 넣어도 기존 장비 서버의 Netty 는 바뀌지 않는다. 그래도 testkit 전체를 돌린다(§12.4).

**slf4j 1.7 에서 생기는 일.** Milo·`netty-channel-fsm`·`strict-machine` 의 클래스 파일을 모두 훑어 slf4j 2 전용 API 를 찾았다.
부르는 곳은 `milo-stack-core` 의 `NonceUtil` 한 곳뿐이다.

- `NonceUtil` 은 처음 쓰일 때 `milo-nonce-util-secure-random` 스레드를 띄워 `SecureRandom` 을 시드한다.
  시드한 뒤 `Logger.atLevel(...)` 로 걸린 시간을 남기는데, slf4j 1.7 에는 이 메서드가 없어 그 스레드가 `NoSuchMethodError` 로 끝난다.
- 시드한 `SecureRandom` 은 로그 호출보다 먼저 자리에 놓이므로 nonce 는 정상이다. 스파이크에서 세션 생성·Read·Write·구독이 모두 됐고 `isSecureRandomSeeded()` 는 true 였다.
- 그 뒤에 완료하는 `SEED_FUTURE` 는 끝내 완료되지 않는다. 그래서 **`NonceUtil.blockUntilSecureRandomSeeded()`·`secureRandomSeeded()` 를 부르지 않는다.**
  Milo 의 예시 서버는 static 초기화에서 이것을 부르는데, 그대로 옮기면 시간 초과로 끝난다(스파이크에서 3초 `TimeoutException`). Milo 자체는 이 future 를 기다리지 않는다.
- 남는 흔적은 첫 OPC UA 장비가 뜰 때 콘솔에 찍히는 `Exception in thread "milo-nonce-util-secure-random" java.lang.NoSuchMethodError` 한 덩어리다.
  JVM 에서 한 번만 나온다. `OpcUaRuntime` 이 첫 OPC UA 장비를 띄우기 직전에 까닭을 적은 INFO 한 줄을 남겨 오류로 오해하지 않게 한다(§13-11).
- slf4j 를 2.x 로 올리는 길은 막혀 있다. logback 1.2 는 slf4j 2 의 provider 를 내지 않아 앱 로그 전체가 NOP 로 빠진다. Spring Boot 3(logback 1.4+) 때 함께 풀린다(§16).

### 2.5 Milo 1.1 의 구조에서 설계에 걸리는 것

1.1.8 소스(`*-sources.jar`)로 확인했다. "스파이크" 표시는 CTS 와 같은 classpath(Java 17, slf4j 1.7.36, logback 1.2, Netty 4.1.141)에서
최소 서버·클라이언트를 직접 돌려 본 결과다(`logs/upgrade/6-opcua-doc/MiloProbe.java`, `probe-results.txt`).

| 사실 | 설계에 주는 영향 |
|---|---|
| 서버는 `OpcUaServerConfig.builder()` → `new OpcUaServer(cfg, transportFactory)` → `startup()`. 정지는 `shutdown()`(CompletableFuture). 전송 계층은 생성자에 넘기는 `OpcServerTransportFactory` 가 만든다 | `OpcUaIOServer.run()` 의 뼈대(§3.1). CTS 가 만든 transport 를 넘긴다 |
| None/Anonymous 엔드포인트 하나면 서버 인증서·`CertificateManager` 없이 뜬다(스파이크, 48 ms) | 1단계는 인증서를 만들지 않는다(§11) |
| `EndpointConfig` 의 광고 URL 은 `scheme://hostname:bindPort/path`. **광고 포트를 따로 둘 수 없다** | TCP 프록시를 앞에 두고 Milo 를 다른 포트에 묶는 방식은 쓸 수 없다. 클라이언트가 GetEndpoints 의 URL 로 다시 붙기 때문이다. Milo 가 장비 포트에 직접 바인드한다 |
| 기본 바인드 포트는 12685 (`Stack.DEFAULT_TCP_PORT`) | CTS 는 늘 장비 포트를 넘긴다. 편집기 기본값은 4840 |
| namespace URI 가 서버 applicationUri 와 같으면 index 1(서버 로컬)을 같이 쓴다. 다르면 첫 사용자 namespace 가 **2** 다(스파이크) | 두 URI 를 늘 다르게 만든다. 사용자가 적는 `namespaceUri` 가 applicationUri 와 같으면 막는다(§8) |
| `OpcTcpServerTransportConfig` 로 transport 마다 executor·event loop·`bootstrapCustomizer`·`channelPipelineCustomizer` 를 줄 수 있다. 주지 않으면 `Stack.sharedEventLoop()`·`sharedExecutor()` 를 쓴다 | 공유 풀을 그대로 쓴다. 장비마다 이벤트 루프 두 개를 만드는 지금보다 가볍다. 대신 **이벤트 루프에서 sleep 하면 모든 OPC UA 장비가 멈춘다**(§7.2) |
| 전송 계층은 요청마다 `ServerApplicationContext.handleServiceRequest(ServiceRequestContext, request)` 를 부르고 응답을 `CompletableFuture` 로 받는다. `ServiceRequestContext.getChannel()` 이 그 클라이언트의 Netty `Channel` 이다 | **System Error 의 자리.** CTS transport 가 `bind` 에서 받은 context 를 감싸 응답을 늦추거나 버린다. 공개 인터페이스만 쓴다(§7.2) |
| `OpcTcpServerTransport.unbind()` 는 리스너와 연결된 자식 채널을 모두 닫는다. 같은 객체에 `bind` 를 다시 부를 수 있다(스파이크: 내린 동안 `ConnectException`, 다시 올린 뒤 새 클라이언트 접속 성공) | DISCONNECT 를 서버를 다시 만들지 않고 건다(§7.2) |
| 0.6 의 `getServiceHandler`·`addServiceHandler` 는 1.x 에서 `protected` 다 | 서비스 핸들러를 밖에서 감싸는 0.6 설계는 버린다. 위의 context 감싸기로 대신한다 |
| `RateLimitingHandler` 는 **JVM 전체에 하나**이고, 처음 쓰일 때 `Stack.ConnectionLimits` 를 읽는다. 기본은 원격 IP 하나당 초당 접속 4회, IP 당 100개, 전체 10,000개. loopback 은 예외 | MK119 한 대가 장비 수십 개에 한꺼번에 붙으면 막힌다. 첫 서버를 띄우기 전에 `Stack.ConnectionLimits.RATE_LIMIT_ENABLED = false` 로 끈다 |
| `Stack.releaseSharedResources()` 는 공유 풀을 닫는다 | 앱이 끝날 때 한 번만 부른다. 장비 하나를 멈출 때 부르면 다른 장비가 죽는다 |
| 주소 공간: `ManagedNamespaceWithLifecycle` 상속, `UaVariableNode.UaVariableNodeBuilder` 로 노드 생성, `getNodeManager().addNode`. 표준 NodeId 상수는 `NodeIds`(0.6 의 `Identifiers`) | `CtsNamespace`(§6.1) |
| 구독: namespace 가 `onDataItemsCreated/Modified/Deleted`·`onMonitoringModeChanged` 를 `SubscriptionModel` 에 넘긴다. 샘플링도 노드의 `AttributeFilter` 를 지난다(스파이크: 저장소 값을 바꾸자 구독에 42.5 → 7.0 → 8.0 이 왔다) | 값을 밀어 넣지 않아도 샘플링이 꺼내 간다(§6.2) |
| 샘플링으로 읽을 때도 filter 의 `ctx.getSession()` 이 차 있다(스파이크: 세션 없는 읽기 0회) | 세션 유무로 "클라이언트 Read" 와 "샘플링" 을 가를 수 없다. 가를 일도 없다 |
| 노드의 `getFilterChain().addLast(AttributeFilter)`. `setAttribute` 를 재정의하면 Write 를 받는다 | Write 경로(§6.3) |
| Write 의 Variant 타입이 노드 DataType 과 다르면 Milo 가 filter 앞에서 `Bad_TypeMismatch` 로 돌려보낸다(스파이크: Double 노드에 Int32 → `0x80740000`, filter 호출 없음) | CTS 가 타입 비교를 따로 짜지 않는다(§6.3) |
| Value Write 는 `AttributeWriter.writeAttribute` 가 노드의 AccessLevel(또는 AccessLevelEx)에 CurrentWrite 가 없으면 `Bad_NotWritable` 로 돌려보낸다. 타입 비교와 같은 자리, filter 앞이다(소스) | 읽기 전용은 AccessLevel 만 맞게 두면 된다. CTS 가 거절 코드를 짜지 않는다(§6.6) |
| `AddressSpace.historyRead` 의 기본 구현은 모든 노드에 `Bad_HistoryOperationUnsupported`. namespace 가 재정의할 수 있다(소스) | HistoryRead 는 `CtsNamespace` 가 재정의한다(§6.7) |
| Percent deadband 는 `MonitoredDataItem` 이 노드의 EURange 를 쓴다. EURange 가 없으면 걸 수 없다(소스) | 1단계는 표준 응답 그대로(§2.7) |
| 세션 한도 기본값 `OpcUaServerConfigLimits.getMaxSessions() = 100` | 설정 칸 `maxSessions` 로 바꾼다 |
| 인증서는 `DefaultCertificateManager`·`FileBasedTrustListManager`·`DefaultServerCertificateValidator`·`FileBasedCertificateQuarantine` 로 꾸민다. 클라이언트 인증서 자동 수락은 없다 | 3단계(§11) |

### 2.6 시험용 외부 클라이언트

| 도구 | 쓰임 |
|---|---|
| UaExpert (Unified Automation, 무료·등록 필요) | 손으로 Browse·Read·Subscribe·Write. 0단계 스파이크 |
| Prosys OPC UA Browser (무료) | 같은 용도. 두 번째 구현으로 교차 확인 |
| Milo `milo-sdk-client` 1.1.8 | JUnit 통합 시험(`testImplementation`). 스파이크도 이것으로 했다 |
| testkit 최소 클라이언트 | §12.3. 표준 라이브러리 규칙 때문에 직접 짠다 |

### 2.7 표준 서비스 지원 범위

MK119 의 OPC UA 클라이언트가 Read 폴링을 하는지, 구독을 하는지, Browse 를 하는지 아직 모른다(§13-2).
그래서 **데이터를 주고받는 표준 서비스는 가능한 한 다 받는다**(§13-2 결정). OPC UA Part 4 의 서비스 묶음별로 정리한다.
"Milo" 는 Milo 가 이미 하는 것이고 CTS 는 노드만 맞게 만들면 된다. "CTS" 는 CTS 가 짜야 하는 것이다.

| 서비스 묶음 | 서비스 | 누가 | CTS 에서 |
|---|---|---|---|
| Discovery | GetEndpoints, FindServers | Milo | §3.3 |
| SecureChannel·Session | Open/CloseSecureChannel, Create/Activate/CloseSession, Cancel | Milo | 세션 한도는 `maxSessions`(§8) |
| View | Browse, BrowseNext, TranslateBrowsePathsToNodeIds, RegisterNodes, UnregisterNodes | Milo | 노드 트리(§4.4·§4.5)와 BrowseName 을 맞게 만든다. RegisterNodes 는 받은 NodeId 를 그대로 돌려준다(표준이 허용) |
| Attribute — Read | Value 와 그 밖의 속성 전부(DataType, ValueRank=Scalar, AccessLevel, UserAccessLevel, MinimumSamplingInterval, Historizing, DisplayName, Description …) | Milo + CTS filter | Value 는 §6.2. Description 은 Simulation 이름(하위 장비 노드는 `<장비 이름> / <Simulation 이름>`) |
| Attribute — Write | Value | CTS filter | §6.3·§6.6. 그 밖의 속성 Write 는 WriteMask 가 0 이라 Milo 가 `Bad_NotWritable` |
| Attribute — Write 의 덤 | IndexRange, DataValue 안의 StatusCode·SourceTimestamp | CTS filter | 스칼라 노드라 IndexRange 는 `Bad_IndexRangeInvalid`. StatusCode·타임스탬프를 같이 쓰면 `Bad_WriteNotSupported`(표준이 허용하는 응답) |
| Attribute — HistoryRead | ReadRawModifiedDetails(raw) | **CTS** | 노드마다 메모리 링 버퍼(§6.7). Processed·AtTime·Event·Modified 는 `Bad_HistoryOperationUnsupported` |
| Attribute — HistoryUpdate | — | — | 받지 않는다(`Bad_HistoryOperationUnsupported`). 시험 장비의 이력을 클라이언트가 고칠 일이 없다 |
| Subscription | Create/Modify/DeleteSubscriptions, SetPublishingMode, Publish, Republish, TransferSubscriptions | Milo | 그대로 |
| MonitoredItem | Create/Modify/DeleteMonitoredItems, SetMonitoringMode, SetTriggering. DataChangeFilter trigger 3종·Absolute deadband·queueSize·discardOldest | Milo | 샘플링은 §6.2 |
| MonitoredItem — Percent deadband | | Milo | EURange 가 있는 AnalogItemType 노드에만 걸린다. 1단계 노드는 BaseDataVariableType 이라 표준대로 `Bad_FilterNotAllowed`. EURange 는 노드 모델(4단계)에서 |
| Server 객체(ns=0) | ServerStatus(State·CurrentTime·StartTime), ServerCapabilities, NamespaceArray, ServerDiagnostics | Milo | 그대로. 클라이언트가 ServerStatus 로 살아 있는지 보는 경우가 많다 |

받지 않는 것과 까닭:

| 서비스 | 응답 | 까닭 |
|---|---|---|
| NodeManagement(AddNodes·DeleteNodes·AddReferences·DeleteReferences) | `Bad_ServiceUnsupported` | 주소 공간은 CTS 의 Simulation 이 정한다. 클라이언트가 바꾸지 않는다 |
| Query(QueryFirst/Next) | `Bad_ServiceUnsupported` | 현장 서버도 거의 내지 않는다 |
| Method Call | `Bad_MethodInvalid` 등 | 데이터 주고받기가 아니다. 노드 모델(4단계) 뒤 |
| Event·Alarms & Conditions | Event 필터 구독은 Milo 가 받지만 이벤트가 없다 | 데이터 주고받기가 아니다(§16) |

---

## 3. 실행 구조

### 3.1 그림

```text
DeviceService.startDevice
  └─ IOServerInstances.addServerInstance(device)          ← OPC_UA 를 NETTY_PROTOCOLS 에 넣어 같은 길로 온다
       └─ IOServerFactory.ioServer(device)
            ├─ OPC_UA 면 new OpcUaIOServer(device, errors)
            └─ setServerData(new OpcUaData(...))
       └─ ioServer.start()  (장비당 스레드 하나 — 지금과 같다)

OpcUaIOServer.run()
  ├─ OpcUaServerConfig: applicationUri, endpoint(host·port·path, None/Anonymous), limits(maxSessions)
  ├─ new OpcUaServer(cfg, profile -> transport)   ← transport = new CtsTransport(이 장비)
  ├─ CtsNamespace 등록 (ns=2)         ← 노드는 OpcUaData.indexSimulations 가 만든다
  ├─ startup().get()                  ← transport.bind 가 실패하면 bindError
  └─ interrupt 를 기다린 뒤 shutdown().get()

CtsTransport implements OpcServerTransport       ← 장비마다 하나
  ├─ 안에 OpcTcpServerTransport 하나(공유 이벤트 루프·executor)
  ├─ bind(ctx, addr)   ctx 를 CtsApplicationContext 로 감싸 안쪽 bind 에 넘긴다. ctx·addr 를 기억한다
  ├─ unbind()          안쪽 unbind — 리스너와 연결된 채널을 모두 닫는다
  └─ rebind()          기억한 ctx·addr 로 다시 bind (DISCONNECT 해제)

CtsApplicationContext implements ServerApplicationContext
  └─ handleServiceRequest(rc, req)    ← System Error·markRx·서비스 로그(§7.2). 나머지 메서드는 위임

OpcUaRuntime (@Component, 하나)
  ├─ @PostConstruct  Stack.ConnectionLimits.RATE_LIMIT_ENABLED = false
  ├─ 첫 장비 기동 전 INFO 한 줄       ← NonceUtil 스레드 오류 안내(§2.4)
  └─ @PreDestroy     모든 OPC UA 장비가 멈춘 뒤 Stack.releaseSharedResources()
```

### 3.2 `IOServer` 에서 바꿀 것

`IOServer` 의 전송 계층 부분만 재정의할 수 있게 연다. 바깥에서 보는 API 는 그대로다.

| 지금 | 바꿈 | `OpcUaIOServer` 의 구현 |
|---|---|---|
| `run()` 이 Netty 부트스트랩 | 그대로(상속해서 재정의) | §3.1 |
| `private unbindPort()` / `rebindPort()` | `protected` | `CtsTransport.unbind()` / `rebind()`(§7.2) |
| `isListening()` = `serverChannel.isActive()` | 그대로(재정의) | Milo 서버가 기동했고 DISCONNECT 중이 아님 |
| `sessions` 필드 | `getSessions()` 를 재정의 | `channelPipelineCustomizer` 로 채널마다 원격 주소·접속 시각을 넣고 `closeFuture` 로 뺀다. 지금 `constructPipeline`·`channelInactive` 와 같은 자리다 |
| `markRx()` 를 디코더가 부른다 | 그대로 | `CtsApplicationContext.handleServiceRequest` 가 요청마다 부른다 |

### 3.3 엔드포인트 host

- 장비 host 가 특정 IP 면 바인드 주소와 광고 hostname 이 모두 그 IP 다.
- host 가 `0.0.0.0` 이면 모든 인터페이스에 바인드한다. 광고 hostname 은 Milo 예시 서버처럼 이 기계의 hostname·IP 마다
  엔드포인트를 하나씩 둔다(`HostnameUtil.getHostnames("0.0.0.0", true, false)` + `getHostname()`).
  hostname 을 `0.0.0.0` 그대로 두면 `opc.tcp://0.0.0.0:<port>/…` 를 광고해 다른 PC 의 클라이언트가 그 주소로 다시 붙지 못한다.
- GetEndpoints 는 요청 URL 의 host 와 같은 hostname 의 엔드포인트만 돌려준다. 맞는 것이 없으면 모두 돌려준다(스파이크, 아래).
  그래서 클라이언트는 자기가 붙은 주소 그대로의 엔드포인트를 받는다.

  | 등록한 hostname | 요청 URL 의 host | 돌려받은 엔드포인트 |
  |---|---|---|
  | localhost, 172.16.1.207, `<기계 이름>` | `localhost` | `opc.tcp://localhost:…` 하나 |
  | 〃 | `172.16.1.207` | `opc.tcp://172.16.1.207:…` 하나 |
  | 〃 | `127.0.0.1`(등록 안 함) | 셋 다 |
  | `0.0.0.0` | `172.16.1.207` | `opc.tcp://0.0.0.0:…` — 쓸 수 없다 |

- host 가 특정 IP 면 그 IP 에만 바인드한다. 127.0.0.1 로는 붙지 못한다(다른 프로토콜과 같다).
- 광고 주소를 따로 정하는 칸(`advertisedHost`)은 두지 않는다(§3.5, §13-10). 같은 망에서는 필요 없고, NAT·Docker 뒤에서 쓸 일이 생기면 그때 더한다.

### 3.4 패킷 로그

장비의 `log` 가 켜져 있으면 지금처럼 `logs/packet/<장비 이름>.log` 에 쓰되, 바이트 덤프가 아니라 **서비스 단위**로 쓴다.
OPC UA 청크는 길고, 3단계에서 암호화되면 덤프가 쓸모없다.

```text
26-11-25 10:15:02 INFO  : RX ReadRequest from 10.0.0.5:51234 — 3 nodes
26-11-25 10:15:02 INFO  : TX ReadResponse — Good ×3
26-11-25 10:15:05 INFO  : RX WriteRequest from 10.0.0.5:51234 — ns=2;s=Valve1.Cmd = Int32 1
26-11-25 10:15:05 INFO  : TX WriteResponse — Good
```

### 3.4.1 Device 와 서버·엔드포인트 (2026-11-30)

**1 Device : 1 서버 : 1 포트 : 1 path** 다. 엔드포인트는 저장하지 않고 장비에서 계산한다.

| OPC UA | CTS |
|---|---|
| 서버(applicationUri 하나, 노드 트리 하나) | Device 하나. applicationUri 는 `urn:onionsoftware:cts:server:<장비 이름>` |
| 엔드포인트(URL × 보안 방식) | 광고 hostname(§3.3) × `endpointPath` × 보안. 1단계는 None 하나라 host 가 특정 IP 면 정확히 1개 |
| 노드 | Simulation 하나(§4.1). 게이트웨이면 하위 장비 target 도 노드(§4.5) |

- 여러 장비가 한 포트를 path 로 나눠 쓰는 방식은 두지 않는다. 엔드포인트 중복 검사, 장비마다 IOServer 하나, DISCONNECT(포트를 닫는다)가 모두 "장비 = 포트" 를 전제한다.
  여러 장비를 한 주소로 모으는 것은 게이트웨이가 맡는다.
- `endpointPath` 는 흉내 내는 실제 장비의 URL 모양을 맞추는 칸이다(지멘스 S7-1500 은 path 없음, Prosys 는 `/OPCUA/SimulationServer` 등).
- 엔드포인트 URL 을 편집기·대시보드에 보이는 것은 제안만 했고 구현하지 않았다.

### 3.5 광고 주소 `advertisedHost` 가 필요한 경우 (§13-10)

> 두지 않기로 했다(2026-11-30). 아래는 나중에 필요해질 때를 위한 기록이다.

OPC UA 클라이언트는 두 번에 걸쳐 붙는다.

```text
1. 클라이언트가 아는 주소(discovery URL)로 GetEndpoints   opc.tcp://192.168.0.10:4840
   → 서버가 엔드포인트 목록을 준다. 각 항목에 endpointUrl 이 들어 있다. 이 URL 은 서버가 아는 자기 hostname 으로 만든다
2. 클라이언트가 목록에서 하나를 골라 그 endpointUrl 로 다시 붙는다(OpenSecureChannel·CreateSession)
```

많은 클라이언트가 2에서 처음 주소가 아니라 **서버가 알려 준 endpointUrl** 로 붙는다. 서버가 아는 자기 주소에 클라이언트가 닿을 수 있으면 문제가 없다.
닿을 수 없으면 1은 되는데 2에서 접속이 안 되는 이상한 장애가 난다. `advertisedHost` 는 endpointUrl 에 넣을 host 를 사람이 정하는 칸이다.

닿을 수 없는 경우:

| 경우 | 서버가 아는 자기 주소 | 클라이언트가 붙은 주소 | 결과 |
|---|---|---|---|
| CTS 가 Docker 컨테이너 안(`-p 4840:4840`) | 컨테이너 IP 172.17.0.2 | 호스트 PC IP 192.168.0.10 | Milo 가 맞는 hostname 을 못 찾아 목록 전부(172.17.0.2 …)를 준다 → MK119 는 172.17.0.2 에 닿지 못한다 |
| NAT·포트 포워딩 뒤 | 사설 IP 10.0.0.5 | 공유기 바깥 주소 203.0.113.7 | 같다 |
| 기계 이름을 DNS 가 모름 | `DESKTOP-ABC`(IP 목록에도 클라이언트가 쓴 주소가 없을 때) | 다른 망의 주소 | 기계 이름을 풀지 못한다 |

- 같은 망에서 CTS 를 PC 에 바로 띄우는 지금의 운영 방식(매뉴얼)에서는 필요 없다. 클라이언트가 붙은 IP 가 서버의 인터페이스 IP 라 Milo 가 그 IP 의 엔드포인트만 돌려준다(§3.3 표).
- 이 칸이 있어도 **포트는 바꿀 수 없다**(Milo 는 광고 포트 = 바인드 포트, §2.5). Docker·NAT 에서 바깥 포트와 안쪽 포트가 같아야 한다.
- 일부 클라이언트는 "endpointUrl 의 host 를 처음 주소로 바꿔 붙기" 옵션이 있다. MK119 가 그렇게 하면 이 칸 없이도 된다(§13-2 확인 때 함께 본다).
- 칸 하나와 엔드포인트 hostname 목록을 바꾸는 일이라 나중에 더해도 다른 설계에 걸리는 것이 없다.

---

## 4. 주소 공간과 target

### 4.1 노드 = Simulation (1단계)

| 방식 | 내용 | 장점 | 단점 |
|---|---|---|---|
| **A. Simulation = 노드 (권장)** | 장비의 Simulation 하나가 Variable 노드 하나. 노드 타입은 첫 정책의 `data_type` | 새 테이블·새 화면이 없다. 시뮬레이션 편집기·일괄 등록·Test Plan 이 그대로다. EtherNet/IP·BACnet 과 같다 | 값이 안 바뀌는 노드도 STATIC Simulation 으로 등록해야 한다. 노드 메타데이터(단위, 설명, EURange)가 없다 |
| B. 노드 모델 | 장비(또는 GENERIC 의 프로토콜 정의처럼 여러 장비가 나눠 쓰는 모델)에 노드 목록을 둔다. Simulation 은 값만 | 실제 서버처럼 노드가 먼저 있다. Browse 계층·DisplayName·EngineeringUnits·EURange | 새 엔터티·편집 화면·엑셀 import·Java/JS 검사기 쌍이 모두 새로 필요하다 |
| C. NodeSet2 XML import | 표준 파일로 주소 공간을 받는다 | 실제 장비의 모델을 그대로 옮긴다 | B 위에 얹는 일이다. Milo 0.6·1.1 에는 NodeSet2 importer 가 없다 |

A 로 시작한다. MK119 가 Browse 로 메타데이터를 읽어야 하면 B 를 4단계로 올린다(§13-3).

### 4.2 target 형식

```text
ns=2;s=Boiler1.Temperature     문자열 식별자. 대소문자를 가린다
ns=2;i=1001                    숫자 식별자. 0 ~ 4294967295
s=Boiler1.Temperature          ns 를 빼면 2 로 본다 — 저장할 때 ns=2; 를 붙인다
```

- ns 는 2 만 받는다. 0·1 은 표준·서버 로컬 노드라 CTS 가 만들 수 없다.
- `nsu=<uri>;` 형식은 받지 않는다. 클라이언트가 nsu 로 부르는 것과 무관하다 — 서버는 NamespaceArray 로 답한다.
- `g=`(GUID)·`b=`(ByteString)는 1단계에서 받지 않는다. 현장 장비에서 드물다.
- `s=` 식별자는 비어 있으면 안 되고 앞뒤 공백을 뗀다. `;` 는 식별자 안에 올 수 있다(첫 `s=` 뒤는 모두 식별자다).

### 4.3 정규화 (`ServerDataCells.canonical`)

| 입력 | 저장·색인 표기 | 까닭 |
|---|---|---|
| `s=A.B` | `ns=2;s=A.B` | ns 를 빼고 적어도 같은 노드 |
| `ns=02;i=0010` | `ns=2;i=10` | 번지 앞자리 0 제거와 같은 이유(같은 노드를 두 이름으로 부르지 않는다) |
| ` ns=2;s=A ` | `ns=2;s=A` | 앞뒤 공백 |
| `ns=2;s=a` / `ns=2;s=A` | 그대로, 서로 다른 노드 | OPC UA 문자열 NodeId 는 대소문자를 가린다. XGT 처럼 대문자로 바꾸지 않는다 |

`ServerDataCells.of()` 는 칸 하나(정규화된 NodeId)를 낸다. 노드 하나가 값 하나라 여러 칸을 덮는 경우가 없다.

### 4.4 Browse 트리

Objects 아래에 장비 폴더 하나를 두고, 문자열 식별자를 `.` 으로 나눠 폴더를 만든다.

```text
Objects
└─ <장비 이름>                     (Folder)
   ├─ Boiler1                     (Folder)      ← ns=2;s=Boiler1.Temperature, ns=2;s=Boiler1.Pressure
   │  ├─ Temperature              (Variable)
   │  └─ Pressure                 (Variable)
   └─ 1001                        (Variable)    ← ns=2;i=1001 은 폴더 없이 바로 아래
```

- Variable 의 NodeId 는 target 그대로다. BrowseName·DisplayName 은 마지막 조각이다(`Temperature`).
- 폴더 NodeId 는 Variable 과 겹치지 않게 따로 만든다(예: `ns=2;s=<장비 이름>/Boiler1`). 폴더는 Browse 용이라 클라이언트가 NodeId 를 외울 일이 없다.
- 구분자(`.` 또는 `/`)는 §13-5 에서 정한다. Kepware 류 서버가 `Channel.Device.Tag` 를 쓰므로 `.` 을 권한다.

### 4.5 하위 장비 노드 (게이트웨이)

현장의 OPC UA 서버는 PLC 처럼 장비가 직접 내는 것과, Kepware·SCADA 처럼 여러 장비를 모아 내는 게이트웨이가 있다.
OPC UA 장비가 두 모양을 다 흉내 내도록, 자기 노드(§4.1) 말고도 **하위 장비의 노드**를 가질 수 있게 한다.

```text
OPC UA 장비 "GW-1" (포트 4840), 하위 장비 = [Modbus-1, BACnet-3]   (opcua_gateway_members, §8.2)

Objects
└─ GW-1                                   (Folder)
   ├─ Boiler1 …                           ← GW-1 자신의 Simulation 노드(§4.1·§4.4) — ns=2;s=Boiler1.Temperature
   ├─ Modbus-1                            (Folder)  ← 하위 장비
   │  ├─ 3_100      (UInt16, 읽기·쓰기)    ns=2;s=Modbus-1.3_100
   │  ├─ 3_200      (Float, 읽기·쓰기)     ns=2;s=Modbus-1.3_200   ← FP32, 레지스터 둘
   │  └─ 4_10       (Int16, 읽기 전용)     ns=2;s=Modbus-1.4_10    ← Input Register(FC4)
   └─ BACnet-3                            (Folder)
      └─ analog_value_1 (Float)           ns=2;s=BACnet-3.analog_value_1
```

| 항목 | 규칙 |
|---|---|
| 하위 장비 | 테이블 `opcua_gateway_members`(게이트웨이 id, 하위 장비 id, §8.2). 한 장비를 여러 게이트웨이에 넣을 수 있다 |
| 넣을 수 없는 장비 | 자기 자신, 다른 OPC_UA 장비(순환·중첩 방지), DB 장비(`ServerData` 가 없다) |
| 노드 | 하위 장비의 Simulation target 하나에 노드 하나. enabled 여부와 상관없이 등록된 Simulation 모두 — 장비의 주소는 시뮬레이션이 꺼져도 있다 |
| 같은 target 에 Simulation 이 여럿 | 노드는 하나. 타입은 id 가 가장 작은 Simulation 의 첫 정책 `data_type` |
| NodeId | `ns=2;s=<하위 장비 이름>.<정규화된 target>`. 장비 이름은 DB 에서 유일하다(`devices.name` unique) |
| Browse | 게이트웨이 폴더 아래 하위 장비 이름의 폴더, 그 아래 target 노드. target 안의 `.`(SNMP OID 등)로는 더 나누지 않는다 |
| BrowseName·DisplayName | target 그대로(`3_100`, `.1.3.6.1.4.1.9999.1`) |
| 타입 | §5.1 |
| 읽기·쓰기 | 하위 장비 프로토콜로 그 target 을 쓸 수 있으면 읽기·쓰기, 아니면 읽기 전용(§6.6) |
| 이름 충돌 | 게이트웨이 자신의 target 이 `<하위 장비 이름>.` 으로 시작하면 하위 노드와 겹친다. 검사에서 막는다(§10.4) |
| 장비 이름을 바꾸면 | 그 장비 노드의 NodeId 가 바뀐다. Kepware 도 같다. 게이트웨이 주소 공간을 다시 만든다 |
| 하위 장비를 지우면 | 게이트웨이의 행은 **남는다.** 게이트웨이가 떠 있는 동안 그 장비의 노드도 남아 `Bad_ConfigurationError` 를 낸다(라우팅 대상이 없는 게이트웨이, §8.2) |

하위 장비는 자기 프로토콜로도 그대로 동작한다. 같은 Modbus 장비를 MK119 가 Modbus 로 직접 폴링하면서 동시에 GW-1 의 OPC UA 로도 읽을 수 있다.

---

## 5. 데이터 타입

`DataType` enum 에 새 값을 넣지 않는다. EtherNet/IP 처럼 기존 이름을 OPC UA DataType 에 대응시킨다.
OPC UA 바이너리 인코딩은 little-endian 이고 바이트 순서는 사용자에게 보이지 않는다. EtherNet/IP 와 같이 BA·DA·HA 하나만 둔다.

| CTS DataType | OPC UA DataType | 비고 |
|---|---|---|
| **FP64HA** | Double | 목록 첫 항목 = 화면 기본값(§13-4) |
| FP32DA | Float | |
| SI32DA | Int32 | |
| UI32DA | UInt32 | |
| SI16BA | Int16 | |
| UI16BA | UInt16 | |
| SI8 | SByte | |
| UI8 | Byte | |
| SI64HA | Int64 | `double` 로 담으므로 ±2^53 을 넘으면 정밀도를 잃는다. 지금 `ServerDataValueRules` 의 SI64 범위는 `Long` 전 범위라 이를 막지 않는다(§16) |
| BINARY | Boolean | |

- 넣지 않는 것: UInt64(`DataType` 에 UI64 가 없다), String·DateTime·ByteString·배열·구조체(`ServerData` 는 숫자 하나를 담는다).
- 폭 없는 INTEGER·FLOAT 는 받지 않는다. OPC UA 클라이언트에게는 Variant 타입이 곧 계약이라 폭을 정해야 한다.
- 값 범위 검사는 `ServerDataValueRules` 를 그대로 쓴다(SI16BA 면 −32768~32767).

### 5.1 하위 장비 노드의 타입

하위 장비 Simulation 의 `data_type` 을 OPC UA 타입으로 옮긴다. 바이트 순서(AB/BA, AD/CB/BC/DA …)는 하위 장비 쪽에서 풀고,
OPC UA 에는 해석된 숫자만 나간다.

| 하위 장비 `data_type` | OPC UA DataType |
|---|---|
| UI8 / SI8 | Byte / SByte |
| UI16·· / SI16·· | UInt16 / Int16 |
| UI32·· / SI32·· | UInt32 / Int32 |
| SI64·· | Int64 |
| FP32·· / FP64·· | Float / Double |
| BINARY (Modbus 코일·입력, XGT 비트, BACnet binary, RCU DI …) | Boolean |
| FLOAT | Double |
| INTEGER | `ServerDataValueRules.integerRange` 를 담는 가장 작은 타입: SNMP → Int32, BACnet multi_state → UInt32, RCU `@RCUAI` → Int16, 그 밖 → Int64 |

GENERIC·RCU RS 는 프로토콜 정의의 targetInfo 가 정한 타입을 쓰므로(`DataTypeRules.allowed(device, target)`) 같은 표를 탄다.

---

## 6. 값 흐름

### 6.1 주소 공간 만들기

- `OpcUaData extends ServerData` 가 `Map<String, Double> values`(정규화 NodeId → 값)와 노드별 마지막 쓰기 시각을 든다.
- `OpcUaData.indexSimulations` 를 재정의한다. 부모 색인을 만든 뒤, 바뀐 노드 집합을 `CtsNamespace` 에 알린다.
  - 새 target → Variable 노드 추가. 타입은 §5 표, AccessLevel 은 §6.6, 이력이 켜져 있으면 HistoryRead 비트와 Historizing=true(§6.7).
  - 없어진 target → 노드 삭제. 그 노드를 모니터링하던 클라이언트는 `Bad_NodeIdUnknown` 을 받는다.
  - 타입이나 Read only 가 바뀐 target → 지우고 다시 만든다.
- 장비 기동 직후 첫 색인도 같은 길로 만든다. 노드를 만드는 곳이 한 곳뿐이다.
- Milo 서버가 아직 기동 중이면 `CtsNamespace` 가 마지막 집합을 들고 있다가 기동 뒤에 만든다.

### 6.2 Read 와 Subscribe: 꺼내 가기

- Variable 노드에 `AttributeFilter` 를 달아 Value 속성을 읽을 때 `OpcUaData` 에서 그 순간 값을 꺼내 DataValue 를 만든다.
  - Variant: §5 표의 타입으로 바꾼 값
  - StatusCode: 1단계는 Good. 2단계는 노드별 품질(§7.3)
  - SourceTimestamp: 그 노드에 마지막으로 쓴 시각(시뮬레이션·API·프로토콜 쓰기 모두)
  - ServerTimestamp: 지금
- Subscription 은 `SubscriptionModel` 이 samplingInterval 마다 같은 길로 읽어 비교한다. 샘플링이 filter 를 지나는 것은 스파이크로 확인했다(§2.5).
  - 값 저장소가 `ServerData` 하나뿐이라 화면·잠금·Test Plan 과 어긋날 수 없다.
  - 패킷 경로에서 DB 를 조회하지 않는다는 원칙도 지킨다.
- filter 안에서는 `OpcUaData` 를 읽기만 하고 막히는 일을 하지 않는다. 모든 OPC UA 장비가 나눠 쓰는 Milo 스레드에서 불릴 수 있다.
- STATIC 시뮬레이션은 주기마다 같은 값을 쓴다. SourceTimestamp 는 그때마다 바뀐다.
  기본 trigger(StatusValue)를 쓰는 클라이언트에는 알림이 가지 않고, StatusValueTimestamp 를 쓰면 간다. 주기적으로 값을 새로 받는 실제 장비와 같다.

### 6.3 클라이언트 Write

```text
WriteRequest(ns=2;s=Valve1.Cmd, Variant(Int32 1))
  → Milo: AccessLevel 에 CurrentWrite 가 없으면 Bad_NotWritable (읽기 전용, §6.6)
  → Milo: 노드 DataType 과 Variant 타입 비교 — 다르면 Bad_TypeMismatch (여기까지는 filter 까지 오지 않는다)
  → filter: IndexRange 가 있으면 Bad_IndexRangeInvalid, StatusCode·타임스탬프를 같이 쓰면 Bad_WriteNotSupported
  → filter: ServerDataValueRules 로 범위 검사 — 넘으면 Bad_OutOfRange
  → OpcUaData.setServerData(simulation, value, PROTOCOL_WRITE)
       잠금에 막히면 false — 응답은 Good, 로그만 남긴다(다른 프로토콜과 같다, §6.6)
  → 썼으면 SimulationService.applyStopOnControl(simulation)
  → Good
```

- 노드 `AttributeFilter.setAttribute` 에서 받는다. `ctx.getSession()` 이 없는 호출(내부 쓰기)은 그대로 넘긴다.
- 타입 비교는 Milo 가 먼저 한다(스파이크: Double 노드에 Int32 → `Bad_TypeMismatch`, filter 호출 없음).
- 이 엄격한 비교를 그대로 둔다. Int32 노드에 Double 을 쓰면 실제 서버도 대부분 거절한다.
  MK119 가 타입을 맞춰 쓰는지 보는 것이 이 장비의 쓸모 중 하나다.
- WriteRequest 하나에 노드가 여럿이면 노드마다 위 순서를 따로 밟고 결과도 따로 낸다.

### 6.4 사람 쪽 쓰기

`ServerDataWriteService.write` 한 경로를 그대로 지난다. EtherNet/IP 분기(141행)를 §10.1 의 집합 판정으로 바꾸면
"등록된 노드에만, 노드 타입으로만" 규칙이 OPC UA 에도 걸린다. 잠금·`lockSeconds` 의 뜻은 바뀌지 않는다.

### 6.5 하위 장비 노드의 값 흐름

하위 장비 노드는 값을 따로 두지 않는다. 늘 하위 장비의 `ServerData` 를 본다.

```text
Read / 구독 샘플링 (filter.getAttribute)
  → 하위 장비가 지워졌다(OpcUaRuntime 이 표시, §8.2)      → DataValue(Bad_ConfigurationError)
  → IOServerInstances.getServerInstance(하위 id)          ← BACnet 도 여기 있다. 매번 찾으므로 하위 장비가 재기동해도 옛 객체를 붙들지 않는다
     없음(꺼짐·기동 실패)       → DataValue(Bad_NoCommunication)
     System Error 활성          → DataValue(마지막 값, Bad_CommunicationError)   ← DISCONNECT·DISCARD·TIMEOUT·GARBAGE
     그 밖                      → ServerData.readTyped(target, dataType) → Variant(§5.1), Good

Write (filter.setAttribute, AccessLevel 과 타입은 Milo 가 먼저 본다 — 읽기 전용 target 은 Bad_NotWritable, §6.6)
  → 하위 장비가 지워졌으면 Bad_ConfigurationError, 꺼졌으면 Bad_NoCommunication
  → ServerDataValueRules(하위 프로토콜, target) 로 범위 검사 — 넘으면 Bad_OutOfRange
  → 하위 ServerData.setServerData(simulation, value, PROTOCOL_WRITE)   ← 하위 장비의 잠금 규칙 그대로. 막히면 Good + 로그(§6.6)
  → 썼으면 SimulationService.applyStopOnControl(하위 simulation)
```

- **`ServerData.readTyped(target, dataType)` 을 새로 만든다.** 지금 `readValueAt` 은 Modbus·XGT 에서 레지스터·바이트 하나의 원시 값만 준다.
  `applySetServerData` 가 값을 레지스터·바이트로 펼치는 것의 역방향이다(UI32 DC 면 레지스터 둘을 그 순서로 모아 해석).
  프로토콜별 `ServerData` 하위 클래스가 구현하고, 값을 그대로 담는 프로토콜(SNMP·BACnet·EtherNet/IP·OPC Agent)은 `readValueAt` 과 같다.
  모든 타입·바이트 순서에 대해 "써서 다시 읽으면 같은 값" 왕복 시험으로 맞춘다(§12.1).
- SourceTimestamp 는 그 target 에 마지막으로 쓴 시각이다. 게이트웨이가 하위 장비 `ServerData` 의 변경 리스너(ServerData 화면이 쓰는 것과 같은 길)로
  target 별 시각을 기록한다. 하위 장비가 재기동하면 리스너를 다시 붙인다.
- **주소 공간 갱신.** `OpcUaRuntime` 이 "하위 장비 id → 게이트웨이" 역색인을 든다.
  - `SimulationService.reindexDevice(하위 id)` → 그 장비를 품은 게이트웨이마다 하위 폴더를 다시 만든다.
  - 하위 장비의 이름이 바뀌거나 지워지면 같은 길로 다시 만든다.
  - 게이트웨이의 하위 장비 목록(§8.2)이 바뀌면 다른 설정처럼 게이트웨이 장비를 다시 띄운다.
- 게이트웨이 자신의 System Error(§7)는 서버 전체에 걸리므로 하위 노드에도 걸린다. 하위 장비의 System Error 는 하위 노드의 StatusCode 로만 보인다.
- Test Plan·REST 쓰기에서 게이트웨이 장비의 target 은 자기 노드만이다. 하위 장비의 값은 하위 장비에 쓴다(같은 값이 게이트웨이로 보인다).

### 6.6 쓰기 권한과 쓰기 결과 (§13-6·7·16)

**읽기 전용은 OPC UA 클라이언트의 Write 에만 걸린다.** 사람 쪽 쓰기(편집기·REST·Test Plan, `API_WRITE`)와 시뮬레이션은 읽기 전용 노드에도 쓴다.
Modbus 의 Input Register 를 MK119 는 못 쓰지만 시뮬레이션과 Test Plan 은 바꾸는 것과 같다.

**자기 노드**는 Simulation 의 Read only 칸(§8.1)이 정한다. 기본은 읽기·쓰기다.

**하위 장비 노드**는 "MK119 가 그 장비 프로토콜로 그 target 을 쓸 수 있는가" 로 정한다. 지금 CTS 핸들러가 실제로 쓰는 것을 기준으로 삼아,
같은 값을 두 길로 읽고 쓸 때 결과가 같게 한다.

| 하위 장비 프로토콜 | 읽기·쓰기 | 읽기 전용 | 근거(코드) |
|---|---|---|---|
| MODBUS | `1_`(Coil, FC5), `3_`(Holding Register, FC6·FC16) | `2_`(Discrete Input, FC2), `4_`(Input Register, FC4) | `ModbusHandler` |
| XGT_PLC | 모든 target | — | `XGTHandler` 쓰기 요청이 변수 이름을 가리지 않는다 |
| SNMP | 등록된 OID | — | `SnmpHandler.processSetRequest` |
| BACNET | 등록된 객체 | — | `BACnetHandler` WriteProperty |
| ETHERNET_IP | 등록된 태그 | — | `EthernetIPHandler` |
| OPC_AGENT | — | 모든 target | 쓰기 요청이 없다 |
| DAEYUN_RCU | RS 본문 target 중 정의가 writable 로 둔 것 | `@RCUDI_n`, `@RCUAI_n`, 정의가 writable 로 두지 않은 RS target | DO 제어는 응답만 하고 값을 쓰지 않는다(`DaeyunHandler`) |
| GENERIC | 정의의 `TargetInfo.writable` 이 참인 target | 그 밖 | `Definition.TargetInfo` |

- 판정은 프로토콜별 한 곳(`ServerDataCells` 옆의 `ProtocolWritability.isClientWritable(device, target)`)에 둔다. 게이트웨이와 장비 화면이 같은 답을 쓴다.
- 판정이 바뀌면(프로토콜 정의 저장, Simulation 변경) 노드를 다시 만든다(§6.5 의 역색인 길).
- 코드를 보다 확인한 것: **Modbus FC16 은 지금 응답만 하고 값을 쓰지 않는다**(`ModbusHandler` 의 `FC_16` 분기). 표에서는 FC16 을 쓰기로 쳤다.
  FC16 이 그대로면 "Modbus 로 FC16 쓰기 → OPC UA 로 읽기" 비교가 어긋난다. OPC UA 와 별개로 따로 고칠 일이다.
- BACnet 은 표준에서 Input 객체의 Present_Value 가 Out_Of_Service 일 때만 쓰인다. CTS BACnet 은 지금 가리지 않고 쓴다. 위 기준대로 게이트웨이도 쓰기로 둔다.

**쓰기 결과는 까닭마다 다르게 낸다.** 읽기 전용과 잠금은 클라이언트가 응답만 보고 가를 수 있어야 한다(§13-7).

| 상황 | 응답 StatusCode | 값 | 로그 |
|---|---|---|---|
| 읽기 전용 노드 | `Bad_NotWritable` | 그대로 | 서비스 로그 `TX WriteResponse — Bad_NotWritable (read-only)` |
| 타입이 다름 | `Bad_TypeMismatch` | 그대로 | 서비스 로그 |
| 값 범위 밖 | `Bad_OutOfRange` | 그대로 | 서비스 로그 |
| 하위 장비 꺼짐 | `Bad_NoCommunication` | — | 서비스 로그 |
| **잠금에 막힘** | **Good** | 그대로 | 지금의 WARN(`PROTOCOL_WRITE ignored on device … locked by …`) + 서비스 로그 `Good (ignored: locked by API_WRITE)` |
| 씀 | Good | 바뀜 | 서비스 로그 |

- 잠금을 Good 으로 두는 까닭: 다른 프로토콜도 잠금에 막힌 쓰기에 정상 응답을 낸다(Modbus FC6 은 그대로 echo).
  잠금은 "사람이 값을 붙잡아 둔 시험 상태" 이지 장비의 성질이 아니다. 실제 장비에는 잠금이 없으므로 OPC UA 에서만 Bad 를 내면 MK119 가 엉뚱한 오류 처리를 탄다.
- 읽기 전용은 장비의 성질이라 표준 코드로 거절한다. 그래서 두 경우가 응답 코드부터 다르다.

### 6.7 이력 (HistoryRead raw)

- 노드마다 메모리 링 버퍼에 (SourceTimestamp, 값, StatusCode) 를 쌓는다. 쌓는 곳은 SourceTimestamp 를 기록하는 변경 리스너(§6.5)와 같다.
  자기 노드와 하위 장비 노드가 같은 길을 쓴다.
- 크기는 장비 설정 `historySize`(노드당 개수, §8). 0 이면 이력을 끈다(Historizing=false, AccessLevel 에 HistoryRead 비트 없음).
- `CtsNamespace.historyRead` 가 `ReadRawModifiedDetails`(isReadModified=false)만 받는다. startTime·endTime·numValuesPerNode·returnBounds 와
  ContinuationPoint 를 표준대로 처리한다. 그 밖의 details 는 `Bad_HistoryOperationUnsupported`.
- DB 에 남기지 않는다. 장비를 다시 띄우면 이력이 비어 있다. 실제 서버의 "이력 없음" 과 같은 응답(`Good_NoData`)을 낸다.
- 메모리: 표본 하나를 원시 배열 세 칸(long·double·int)으로 두면 약 20바이트다. 기본 1,000개면 노드당 약 20 KB이고, 노드 5,000개면 약 100 MB 다.
  기본값은 0단계 힙 측정(§14)을 보고 정한다.

---

## 7. System Error

### 7.1 기존 모드를 OPC UA 에서 어떻게 보이게 하나

지금 모드는 "응답 바이트" 에 건다. OPC UA 는 응답이 서비스 단위이고, 그 아래 SecureChannel 이 순번을 센다.
바이트 청크를 버리면 다음 청크에서 순번이 어긋나 연결이 끊긴다. 그래서 DISCARD·TIMEOUT 은 **서비스 응답**에 건다.

| 모드 | 지금 뜻 | OPC UA 에서 | 클라이언트가 보는 것 |
|---|---|---|---|
| DISCARD | 응답을 보내지 않는다 | 서비스 응답을 보내지 않는다. 채널·세션은 살아 있다 | 요청마다 timeoutHint 뒤 `Bad_Timeout`. Publish 도 버리므로 구독 keep-alive 가 끊긴다 |
| TIMEOUT | `timeout` 초 늦게 보낸다 | 서비스 응답을 `timeout` 초 늦게 보낸다 | timeoutHint 보다 길면 `Bad_Timeout`, 짧으면 늦은 응답 |
| GARBAGE | 응답 대신 무작위 바이트 `garbageLength` 개 | 응답을 버리고 그 클라이언트의 채널에 무작위 바이트를 쓴다 | UA TCP 헤더를 읽지 못해 연결을 끊고 다시 붙는다 |
| DISCONNECT | 포트를 닫고 연결을 끊는다 | 같다. 연결된 채널을 모두 닫고 리스너를 내린다 | connection refused. 풀리면 다시 붙어 세션을 되살리거나 새로 만든다 |
| SIMULATION | 값을 쓰고 잠근다 | 같다 | 값 변화 |

- 적용 범위는 `handleServiceRequest` 를 지나는 모든 요청이다(GetEndpoints·CreateSession·Read·Write·Browse·Publish …).
  Hello·OpenSecureChannel 은 그 아래 계층이라 걸리지 않는다. 이 차이는 화면의 에러 설명에 적는다.
- 장비당 System Error 는 하나만 활성이라는 규칙, 통계(`ErrorStateStats`)는 그대로다.

### 7.2 구현

모두 `CtsApplicationContext.handleServiceRequest(rc, req)` 와 `CtsTransport` 에서 건다. Milo 의 공개 인터페이스만 쓴다.

| 모드 | 방법 | 확인 |
|---|---|---|
| DISCARD | 원래 context 를 부르지 않고 완료되지 않는 `CompletableFuture` 를 돌려준다. 버린 future 는 `CtsTransport` 가 들고 있다가 에러가 풀릴 때 `completeExceptionally(Bad_Timeout)` 로 정리한다 | 스파이크: 클라이언트는 요청 시간 3초 뒤 `Bad_Timeout`. 모든 요청을 10초 버린 동안 쌓인 future 는 4개(Publish 2, Read 2) — 클라이언트가 Publish 를 미리 두 개만 걸어 두므로 늘지 않는다. 풀어 정리하자 클라이언트 세션이 1초 만에 다시 활성화되고 구독 값이 다시 왔다(버린 동안의 값 하나는 빠짐). 서버 세션은 1개 그대로 |
| TIMEOUT | 원래 context 의 응답 future 를 `timeout` 초 뒤에 완료한다(`CompletableFuture.delayedExecutor` 또는 `taskScheduler`). **sleep 하지 않는다** — Milo 스레드는 모든 OPC UA 장비가 나눠 쓴다 | 스파이크: 1.5초 늦춘 Read 가 1509 ms 에 정상 응답 |
| GARBAGE | 원래 context 를 부르지 않고, `rc.getChannel().writeAndFlush(무작위 바이트)`. 응답 future 는 DISCARD 처럼 들고 있다가 정리한다 | 스파이크: Milo 클라이언트는 무작위 바이트를 메시지 길이로 읽어 `Bad_TcpMessageTooLarge` 로 연결을 끊는다(요청은 1 ms 만에 `Bad_ConnectionClosed`). 서버 쪽 채널도 닫힌다. 클라이언트는 0.7초 만에 다시 붙어 세션을 되살리고 Read 가 된다 |
| DISCONNECT | `CtsTransport.unbind()` — 리스너와 연결된 채널을 모두 닫는다. 풀리면 `rebind()` | 스파이크: 내린 동안 `ConnectException`, 다시 올린 뒤 새 클라이언트가 접속·Read |

같은 자리에서 `markRx()` 와 서비스 로그(§3.4)도 맡는다. 요청 종류는 `req` 의 클래스(`ReadRequest` 등), 원격 주소는 `rc.getChannel().remoteAddress()` 다.

### 7.3 OPC UA 다운 장애 (2단계)

바이트를 망가뜨리는 장애보다 OPC UA 클라이언트가 실제로 자주 마주치는 장애는 노드 품질이다.

| 장애 | OPC UA 에서 보이는 것 | MK119 에서 확인할 것 |
|---|---|---|
| 센서 고장 | 노드 StatusCode `Bad_SensorFailure`, 값은 마지막 값 | Bad 품질을 값으로 저장하지 않는가 |
| 통신 두절(게이트웨이 뒤 장비) | `Bad_CommunicationError` / `Bad_NoCommunication` | 장비 단위 통신 이상으로 표시하는가. **1단계 게이트웨이로 만든다** — 하위 장비를 멈추거나 System Error 를 건다(§6.5) |
| 마지막 값 유지 | `Uncertain_LastUsableValue` / `Uncertain_NoCommunicationLastUsableValue` | Uncertain 을 어떻게 다루는가 |
| 값 멈춤 | StatusCode Good, SourceTimestamp 가 갱신되지 않음 | 오래된 값을 감지하는가 |
| 세션 한도 | CreateSession 에 `Bad_TooManySessions` | 재접속 간격·재시도. 장비 설정 `maxSessions` 로 만든다(1단계) |

- 새 ErrorMode `STATUS` 를 enum **끝에** 붙인다(DB 코드 5). 순서가 곧 DB 코드다(`ErrorModeIntegerConverter`).
- STATUS 는 **SIMULATION 모드에 StatusCode 를 더한 것**이다(§7.4). 값을 쓰고 잠그는 동안 노드가 그 StatusCode 를 낸다. 잠금이 풀리면 Good 으로 돌아가고 시뮬레이션이 다음 주기에 값을 되돌린다.
- StatusCode 를 둘 칸은 §13-8 에서 정한다(아래 §7.4).
- 값 멈춤은 STATUS 의 한 갈래로 둔다(StatusCode Good + 타임스탬프 고정).
- OPC UA 가 아닌 장비에서 STATUS 를 고르지 못하게 에러 검사와 편집기 양쪽에서 막는다.
- Test Plan 에서 품질을 바꾸는 Action 은 이번 범위 밖이다. 필요하면 `TestPlanAction` 에 칸을 더한다.

### 7.4 STATUS 모드의 동작과 저장 (§13-8)

**동작: SIMULATION 모드 + StatusCode.** 지금 SIMULATION 에러(`SimulationErrorJob`)가 하는 일을 그대로 하고, 같은 시간 동안 노드의 StatusCode 를 바꾼다.

```text
STATUS 에러 발동
  1. error_value 를 ServerData 에 ERROR_SIMULATION 으로 쓴다          ← SIMULATION 모드와 같다
  2. simulation_stop 초 동안 잠근다(stopSimulationFor)                 ← 같다. 그동안 시뮬레이션이 값을 바꾸지 못한다
  3. 같은 시간 동안 노드 StatusCode = 고른 코드                         ← STATUS 만의 일
잠금이 풀림
  → StatusCode 는 Good 으로 돌아간다
  → 시뮬레이션이 다음 주기에 값을 다시 쓴다(복구)
```

- 클라이언트는 에러 동안 "에러 값 + 고른 StatusCode" 를 받고, 풀린 뒤 "시뮬레이션 값 + Good" 을 받는다. 값은 늘 `ServerData` 에서 나오므로(§6.2) 화면·REST 와 어긋나지 않는다.
- StatusCode 의 만료는 잠금 만료와 같은 시각이다. OpcUaData 가 노드별로 (StatusCode, 만료 시각)을 들고 읽을 때 비교한다.
- 더 높은 잠금(API_WRITE·PROTOCOL_WRITE)에 막혀 1을 쓰지 못하면 SIMULATION 모드처럼 에러 전체를 건너뛴다. StatusCode 도 걸지 않는다.
- `error_value` 를 비우면 값을 쓰지 않고 지금 값을 그대로 잠근다. 잠긴 동안은 아무도 쓰지 않으므로 SourceTimestamp 도 멈춘다.
  - "Good + 값 비움" 이 §7.3 의 **값 멈춤**이다. 따로 칸을 두지 않는다.
  - "Uncertain_LastUsableValue + 값 비움" 은 마지막 값을 유지한 채 Uncertain 을 낸다.
- 에러 편집기는 SIMULATION 의 칸(Target, Value, Hold seconds)에 Status code 고르기 하나를 더한다. 목록은 §2.1 표의 이름과 Good 이다.

**저장: 에러 스키마 개편으로 푼다.** `errors` 를 공통 테이블 + 모드별 테이블로 나누는 개편(`docs/ERROR_SCHEMA_REDESIGN.md`)에서
STATUS 는 자기 테이블 `error_status`(simulation_id, value NULL 허용, hold_seconds, status_code)를 갖는다. 다른 모드의 칸을 빌려 쓰지 않는다.

---

## 8. 장비 설정 칸

`DeviceSettingsValidator.SETTINGS` ↔ `cts-device-form.js` `SETTINGS` 에 같은 표로 넣는다. 문구까지 같게 한다.

| key | label | 규칙 | 단계 | 뜻 |
|---|---|---|---|---|
| `endpointPath` | Endpoint path | optional. `/` 로 시작, 공백 없음 | 1 | 비우면 `/`. 엔드포인트 URL 의 path |
| `namespaceUri` | Namespace URI | optional. 서버 applicationUri 와 같으면 안 된다 | 1 | 비우면 `urn:onionsoftware:cts:<장비 이름>`. 서버 applicationUri 는 칸 없이 `urn:onionsoftware:cts:server:<장비 이름>` 로 고정한다(둘이 같으면 노드가 ns=1 로 간다, §2.5) |
| `maxSessions` | Max sessions | optional, 1~1000 | 1 | 비우면 100(Milo 기본값). 넘으면 `Bad_TooManySessions` |
| `historySize` | History size | optional, 0~10000 | 1 | 노드당 이력 표본 수(§6.7). 0 이면 이력을 끈다. 비울 때의 기본값은 0단계 힙 측정 뒤 정한다 |
| `securityPolicy` | Security | optional, options | 3 | `None`(비우면) / `Basic256Sha256_Sign` / `Basic256Sha256_SignAndEncrypt`. 엔드포인트는 고른 것 하나 |
| `clientCertificates` | Client certificates | optional, options | 3 | `accept`(비우면, 모두 수락) / `trustList`(trusted/certs 에 있는 것만) |
| `userName`, `userPassword` | User name / Password | optional, 둘 다 있거나 둘 다 없거나 | 3 | 비우면 Anonymous 만. 두면 UserName 만(Anonymous 거절) |

- `PROTOCOLS.OPC_UA = { text: 'OPC UA', transports: ['TCP'], port: { TCP: 4840 }, note: 'OPC UA server (opc.tcp). Each simulation target is a variable node.' }`
- `PROTOCOL_ORDER` 끝과 `ApiController.TRANSPORT_PROTOCOLS` 의 TCP 집합에 `OPC_UA` 를 넣는다.
- 공용 사례 `device-settings-cases.json` 에 OPC_UA 행을 더한다(빈 설정 통과, 잘못된 path, maxSessions·historySize 범위).
- 설정이 바뀌면 다른 프로토콜처럼 장비를 다시 띄운다.
- 하위 장비 목록은 설정 JSON 이 아니라 테이블에 둔다(§8.2). 편집기에서는 같은 폼 안의 칸으로 보인다.

### 8.1 Simulation 의 Read only (§13-6)

자기 노드의 읽기 전용을 정할 곳이다. 노드 하나가 Simulation 하나라(§4.1) Simulation 에 둔다.

| 항목 | 내용 |
|---|---|
| 열 | `simulations.read_only`(int, 0/1). `enabled` 와 같은 꼴. `ddl-auto=update` 가 만들고 옛 행은 NULL = 0 으로 읽는다 |
| 화면 | 시뮬레이션 편집기에 "Read only" 체크. 장비가 OPC_UA 일 때만 보인다. 일괄 등록 엑셀에 `read_only` 열(비우면 0) |
| 다른 프로토콜 | 칸이 보이지 않고 저장할 때 0 으로 둔다. 하위 장비 노드의 읽기 전용은 이 칸이 아니라 프로토콜이 정한다(§6.6) |
| 검사 | OPC_UA 가 아닌 장비에 1 이 오면 `Read only applies to OPC UA devices only.`(Java·JS 같은 문구) |
| 걸리는 곳 | 클라이언트 Write 만(§6.6). Test Plan·REST·편집기·시뮬레이션은 그대로 쓴다 |

### 8.2 게이트웨이 하위 장비 테이블 (§13-13)

하위 장비 목록을 설정 JSON 에 넣지 않고 테이블로 둔다. **FK 는 걸지 않는다.**

```text
opcua_gateway_members
  id          PK (IDENTITY)
  gateway_id  int   게이트웨이 장비 id
  member_id   int   하위 장비 id
  UNIQUE (gateway_id, member_id)
```

하위 장비가 지워져도 행을 지우지 않는다. 게이트웨이 설정에 "없는 장비로 가는 경로" 가 남은 상태가 되고, 이것을 장애 시뮬레이션으로 쓴다.
실제 게이트웨이(Kepware 등)도 뒤의 장비가 사라지면 설정은 그대로이고 태그가 Bad 품질을 낸다.

| 상황 | 게이트웨이 노드 | 클라이언트가 받는 것 |
|---|---|---|
| 하위 장비 꺼짐·기동 실패 | 남는다 | `Bad_NoCommunication` |
| 하위 장비 System Error | 남는다 | `Bad_CommunicationError` |
| **하위 장비를 지움, 게이트웨이는 계속 떠 있음** | 남는다. `OpcUaRuntime` 이 그 장비를 "지워짐" 으로 표시한다 | Read·Write 모두 `Bad_ConfigurationError` |
| 하위 장비를 지운 뒤 게이트웨이 재기동(앱 재시작 포함) | Simulation 까지 지워져 노드를 만들 근거가 없다. 폴더·노드를 만들지 않는다 | `Bad_NodeIdUnknown` |

- 지워짐 표시는 장비 삭제 경로가 `OpcUaRuntime.onDeviceDeleted(id)` 를 불러 건다. 패킷 경로에서 DB 를 보지 않는다는 원칙을 지킨다.
  `DeviceService.deleteDevice` 와 `GroupService.deleteGroup`(JPA cascade 로 장비를 지우므로, 지우기 전에 장비 id 를 모아 부른다) 두 곳이다.
- 노드 수를 지키려고 OpcUaRuntime 은 하위 장비마다 마지막으로 만든 노드 목록(target·타입)을 메모리에 들고 있다. 재기동하면 사라진다.
- 게이트웨이 기동 때 없는 하위 장비 id 를 만나면 WARN 한 줄을 남긴다(`Gateway GW-1: member device 12 does not exist.`).
- 게이트웨이 자신을 지우면 `deleteDevice` 가 그 게이트웨이의 행을 지운다. 그룹 삭제로 남은 게이트웨이 행은 읽는 곳이 없어 해가 없다.
- 없는 장비 id 가 나중에 다른 장비를 가리키는 일은 없다. MariaDB(10.2.4+)·SQL Server 모두 IDENTITY 값을 다시 쓰지 않는다.
- 순서 열은 두지 않는다. Browse 폴더는 하위 장비 이름순이다.
- 게이트웨이가 아닌 장비(OPC_UA 가 아닌 것)의 `gateway_id` 행은 검사가 막는다(§10.4).
- FK 가 없으므로 `DbPortabilityIT` 에는 테이블과 UNIQUE 가 두 DB 에 만들어지는지만 더한다.

---

## 9. 화면

| 화면 | 바꿀 것 |
|---|---|
| 장비 편집기·일괄 등록 상세 폼 | §8 의 칸. 편집기가 기준이고 일괄 등록은 그대로 따른다. 하위 장비(§8.2)는 편집기에서 장비 다중 선택(`cts-select.js`, 라벨 "Member devices"), 일괄 등록 엑셀에서는 장비 이름을 쉼표로 적는다 |
| 장비 삭제 확인 | 지울 장비가 게이트웨이의 하위 장비면 확인 창에 알린다: `This device is a member of gateway GW-1. Its nodes there will report Bad_ConfigurationError.` |
| 장비 편집기(게이트웨이) | 지워진 하위 장비는 `Missing device #12` 로 보이고, 사용자가 빼거나 그대로 둘 수 있다 |
| 시뮬레이션 편집기·일괄 등록(OPC_UA) | "Read only" 체크·`read_only` 열(§8.1) |
| ServerData(게이트웨이) | 자기 노드 카드 + 하위 장비 목록(이름·프로토콜·상태, 각 장비의 ServerData 화면으로 가는 링크). 하위 값은 하위 장비 화면에서 본다 |
| 시뮬레이션 편집기·일괄 등록 | target 입력 보조(`cts-target-aid.js`)에 NodeId 문법·예시. 타입 선택지는 §5 표 |
| ServerData | EtherNet/IP 처럼 키-값 카드 하나(`Node ID` / 값). 2단계에 품질 열 |
| 대시보드 | 그대로. Clients 는 연결 수, Last RX 는 마지막 서비스 요청 시각 |
| Test Plan 편집기 | 그대로. target 칸이 NodeId 를 받고 A4·A6 이 걸린다 |
| 에러 편집기 | 1단계는 그대로. 2단계에 STATUS 모드와 StatusCode 고르기 |

화면 글은 영어로 쓴다.

---

## 10. 검사 규칙

### 10.1 EtherNet/IP 규칙을 집합으로 묶는다

지금 `p == ETHERNET_IP` 로 박힌 판정을 두 집합으로 바꾼다. EtherNet/IP 의 동작은 그대로다.

| 집합 | 뜻 | 들어가는 프로토콜 |
|---|---|---|
| `SIMULATION_DEFINED_TARGETS` | 등록된 Simulation target 에만 쓴다(Test Plan A4, REST 쓰기) | SNMP, BACNET, ETHERNET_IP, **OPC_UA** |
| `SINGLE_TYPE_TARGETS` | target 하나에 Simulation 하나, 타입 하나(A6, 중복 검사) | ETHERNET_IP, **OPC_UA** |

손대는 곳: `TestPlanValidator`(A4·A6·`tagType`), `ServerDataWriteService`, `SimulationService.duplicateTagError`.
A6 의 비교 단위는 EtherNet/IP 가 CIP 타입, OPC UA 가 §5 의 OPC UA DataType 이다.
EtherNet/IP 의 예전 접두어 처리(`legacyPrefixOf`)는 EtherNet/IP 에만 남긴다.

### 10.2 target 검사 (`SimulationTargetValidator` ↔ `cts-target-aid.js`)

| 입력 | 결과 |
|---|---|
| `ns=2;s=A.B`, `s=A.B`, `ns=2;i=7` | 통과 |
| `ns=3;s=A`, `ns=0;i=85` | `OPC UA target must be in namespace 2 (e.g. "ns=2;s=Tag1").` |
| `ns=2;i=abc`, `ns=2;i=4294967296` | `Invalid OPC UA numeric identifier "…". Expected 0..4294967295.` |
| `ns=2;g=…`, `ns=2;b=…`, `nsu=…;s=…` | `Only "s=" and "i=" node ids in namespace 2 are supported.` |
| `ns=2;s=`, `Tag1` | `Invalid OPC UA node id "…". Expected "ns=2;s=<name>" or "ns=2;i=<number>".` |

### 10.3 타입 (`DataTypeRules` ↔ `cts-datatypes.js`)

`DataTypeRules.OPC_UA` 를 §5 표 순서로 둔다. target 형식과 무관하게 같은 목록이다.

### 10.4 게이트웨이 하위 장비

하위 장비는 테이블(§8.2)에 두지만 편집기에서는 설정 칸과 같은 폼에서 고른다. 그래서 검사도 `DeviceSettingsValidator` ↔ `cts-device-form.js` 에 같은 문구로 넣는다.
장비를 저장하는 REST 가 설정과 하위 장비 id 목록을 함께 받아 한 번에 검사한다. 이름 충돌은 Simulation 을 알아야 하므로 서버 검사만 한다.

| 입력 | 결과 |
|---|---|
| OPC_UA 가 아닌 장비에 하위 장비 | `Only OPC UA devices can have member devices.` |
| 새로 넣은 id 가 없는 장비 | `Member device {id} does not exist.` 이미 들어 있던 id 가 지워진 장비인 것은 그대로 저장한다(§8.2) |
| 자기 자신 | `A device cannot be a member of itself.` |
| OPC_UA 장비 | `An OPC UA device cannot be a member of another OPC UA device.` |
| DB 장비 | `DB devices have no server data and cannot be members.` |
| 같은 장비를 두 번 | `Member device "{name}" is listed twice.` |
| 게이트웨이 자신의 target 이 `<member 이름>.` 으로 시작 (`SimulationTargetValidator`, 장비 저장 때도) | `Target "{target}" collides with member device "{name}". Rename the target or remove the member.` |

일괄 등록은 이름을 id 로 바꾼 뒤 같은 검사를 탄다(없는 이름: `Member device "{name}" does not exist.`).

---

## 11. 보안

| 단계 | 엔드포인트 | 인증 |
|---|---|---|
| 1단계 | SecurityPolicy None, MessageSecurityMode None | Anonymous(`AnonymousIdentityValidator`) |
| 3단계 | None + Basic256Sha256(Sign / SignAndEncrypt) 중 설정한 것 | Anonymous 또는 UserName(`UsernameIdentityValidator`) |

- **Basic128Rsa15 는 어느 단계에서도 제공하지 않는다**(CVE-2026-60007). Aes128_Sha256_RsaOaep 등 다른 정책은 MK119 가 요구할 때 더한다.
- 1단계는 서버 인증서가 필요 없다. None/Anonymous 엔드포인트만 두면 `CertificateManager` 없이 뜬다(스파이크).
- 3단계 인증서(Milo 1.1 예시 서버의 구성을 따른다):
  - 장비마다 자체 서명 인증서를 만든다. 인증서의 SAN URI 가 서버의 applicationUri 와 같아야 한다.
  - 파일은 jar 밖 모듈 디렉터리 `pki/opcua/<장비 id>/` 에 둔다(`application.properties`·`logs/` 와 같은 자리).
  - `KeyStoreCertificateStore` 에 키를, `FileBasedTrustListManager` 가 `trusted/`·`issuers/` 를, `FileBasedCertificateQuarantine` 이 `rejected/` 를 맡는다.
    이것들을 `DefaultApplicationGroup`·`DefaultCertificateManager` 로 묶는다. 처음 보는 클라이언트 인증서는 `rejected/` 로 간다.
  - 시험 장비라 "클라이언트 인증서 자동 수락" 옵션을 둔다. Milo 에 없으므로 `DefaultServerCertificateValidator` 자리에 들어갈 검증기를 직접 구현한다.

---

## 12. 시험

### 12.1 단위 시험

| 시험 | 사례 |
|---|---|
| `ServerDataCellsTest` | §4.3 정규화 |
| `DataTypeRulesTest` | OPC_UA 목록과 첫 항목 |
| `SimulationTargetValidatorTest` | §10.2 표 |
| `DeviceSettingsValidatorTest` + `device-settings-cases.json` + `tools/check-device-settings.sh` | §8 칸. Java 와 JS 가 같은 답 |
| `TestPlanValidatorTest` | OPC_UA 의 A4·A6. EtherNet/IP 사례가 그대로 통과하는지 |
| `OpcUaTypesTest` | §5·§5.1 표의 Variant 변환과 경계값 |
| `ServerDataReadTypedTest` | `readTyped` 왕복: Modbus·XGT 의 모든 `data_type`·바이트 순서에서 `setServerData` 로 쓴 값을 `readTyped` 가 그대로 읽는다. 경계값(최댓값·음수·NaN 아닌 실수) 포함 |
| `DeviceSettingsValidatorTest` + 공용 사례 | §10.4 의 하위 장비 규칙 |
| `ProtocolWritabilityTest` | §6.6 표: Modbus 1_·3_ 쓰기, 2_·4_ 읽기 전용, OPC Agent 읽기 전용, RCU AI·DI 읽기 전용, GENERIC 정의의 writable |
| `HistoryBufferTest` | §6.7 링 버퍼: 넘칠 때 오래된 것부터, 기간·개수 제한, ContinuationPoint 이어 읽기 |

### 12.2 JUnit 통합 시험

Milo `milo-sdk-client` 1.1.8 을 `testImplementation` 으로 넣고, `OpcUaIOServer` 를 15900번대 포트에 띄워 본다.
스파이크(`logs/upgrade/6-opcua-doc/MiloProbe.java`)가 아래 일부의 뼈대다.

- Browse: 장비 폴더 아래 §4.4 트리
- Read: 타입별 Variant, StatusCode Good, SourceTimestamp 가 마지막 쓰기 시각
- Subscription: 시뮬레이션이 바꾼 값이 samplingInterval 안에 온다
- Write: 맞는 타입 → `ServerData` 가 바뀌고 stopOnControl 잠금이 걸린다. 틀린 타입 → `Bad_TypeMismatch`. API 잠금 중 → Good 이지만 값은 그대로.
  Read only 노드 → `Bad_NotWritable` 이고 값은 그대로. 같은 노드에 REST 쓰기는 된다
- View·Attribute 덤(§2.7): BrowseNext, TranslateBrowsePathsToNodeIds, RegisterNodes, AccessLevel·Historizing·Description 읽기,
  IndexRange Write → `Bad_IndexRangeInvalid`, Percent deadband → `Bad_FilterNotAllowed`
- HistoryRead raw: 시뮬레이션이 쓴 값들이 시간 순으로 오고, numValuesPerNode 로 끊으면 ContinuationPoint 로 이어진다. `historySize=0` 이면 `Bad_HistoryOperationUnsupported`
- System Error 4종: §7.1 표의 "클라이언트가 보는 것"
- `maxSessions=1` 에서 두 번째 세션 → `Bad_TooManySessions`
- 게이트웨이: Modbus 하위 장비에 UI32·FP32 Simulation → 게이트웨이 노드가 해석된 값을 같은 타입으로 준다.
  게이트웨이 Write → 하위 `ServerData` 가 바뀌고 하위 stopOnControl 잠금. 하위 장비를 멈추면 `Bad_NoCommunication`,
  하위에 DISCONNECT 를 걸면 `Bad_CommunicationError`, 풀면 Good. 하위 Simulation 을 더하면 노드가 생긴다.
  하위 `4_` target 노드에 Write → `Bad_NotWritable`. 하위 장비에 API 잠금 → 게이트웨이 Write 는 Good 이고 값은 그대로
- 게이트웨이 테이블(§8.2): 하위 장비를 `deleteDevice` 로 지우면 행은 남고 그 노드는 `Bad_ConfigurationError`. 그룹 삭제로 지워도 같다. 게이트웨이를 다시 띄우면 `Bad_NodeIdUnknown`
- 같은 IP 에서 장비 20개에 1초 안에 접속 → 모두 성공(rate limit 이 꺼졌는지)

### 12.3 testkit `s28_opc_ua`

testkit 은 파이썬 표준 라이브러리만 쓴다. 다른 프로토콜처럼 `socket`·`struct` 로 패킷을 직접 짠다.

- `tools/testkit/opcua_min.py`: None/Anonymous 전용 최소 클라이언트.
  Hello → OpenSecureChannel → CreateSession → ActivateSession → Browse·Read·Write → CreateSubscription·CreateMonitoredItems·Publish.
- 시나리오: `ZZTMP_` 장비를 15900번대에 만들고 → STATIC·SEQUENCE 시뮬레이션 등록 → Read·Subscribe 로 값 확인
  → Write 후 REST 로 값·잠금 확인 → DISCONNECT 에러를 걸고 접속 거부 확인 → 정리.
- 시나리오에 읽기 전용도 넣는다: Read only Simulation 노드에 Write → `Bad_NotWritable`, 같은 노드를 REST 로 API 잠금 → Write 는 Good 이고 값은 그대로.
- 게이트웨이 시나리오: `ZZTMP_` Modbus 장비와 그것을 하위 장비로 품은 OPC UA 장비를 만들고,
  같은 값을 Modbus(다른 시나리오처럼 소켓으로 짠 FC3 요청, 예: s07 의 `fc6`)와 OPC UA 로 읽어 같은지 본다. OPC UA 로 쓴 값이 Modbus 로 읽히는지,
  `4_` target 노드 Write 가 `Bad_NotWritable` 인지도 본다. 마지막에 하위 장비를 지워 그 노드가 `Bad_ConfigurationError` 를 내는지 본다.
- 최소 클라이언트에 HistoryRead(raw)·TranslateBrowsePaths 를 넣는 것은 JUnit 통합 시험(§12.2)이 맡으므로 testkit 에서는 뺀다.
- 1단계는 파이썬 최소 구현으로 한다(§13-9). 막히면 Milo 클라이언트로 만든 Java probe 를 시나리오가 부르는 길로 바꾼다.

### 12.4 회귀

Milo 를 넣어도 Netty·Guava 버전은 바뀌지 않는다(§2.4). 그래도 `netty-handler` 가 새로 들어오므로
`./gradlew build`·`dbTest`·testkit 전체(약 9분)를 Milo 를 넣기 전과 후에 돌려 비교한다. 기준은 3.0.0 의 결과(315/315)다.

---

## 13. 정할 것 (2026-11-26 결정)

| # | 질문 | 결정 |
|---|---|---|
| 1 | Milo 버전 | **1.1.8**. 1.2.0 이 0단계 전에 정식으로 나오면 그것으로(같은 Netty 4.1 줄) |
| 2 | MK119 의 OPC UA 클라이언트가 무엇을 하나 | 아직 모른다. 그래서 **표준 데이터 접근 서비스를 가능한 한 다 받는다**(§2.7). Read·Subscription·Browse·Write 에 TranslateBrowsePaths·RegisterNodes·HistoryRead(raw)까지. 보안은 3단계 그대로 |
| 3 | 노드 모델 | A(Simulation = 노드) |
| 4 | 기본 타입 | FP64HA(Double) |
| 5 | Browse 폴더 구분자 | `.` |
| 6 | 클라이언트 Write 허용 | **노드마다 읽기 전용을 둔다**(§6.6). 자기 노드는 Simulation 의 Read only(§8.1), 하위 장비 노드는 그 프로토콜로 쓸 수 있는가(Modbus FC2·FC4 영역은 읽기 전용) |
| 7 | 잠금에 막힌 Write 의 응답 | **읽기 전용과 구분한다.** 읽기 전용은 `Bad_NotWritable`, 잠금은 Good + 로그(§6.6) |
| 8 | STATUS 모드 | 동작: SIMULATION 모드 + StatusCode. 값을 쓰고 잠그는 동안 StatusCode, 풀리면 Good 이고 시뮬레이션이 다음 주기에 복구(§7.4). StatusCode 는 에러 스키마 개편의 `error_status` 테이블에 둔다(`docs/ERROR_SCHEMA_REDESIGN.md`) |
| 9 | testkit 클라이언트 | 일단 파이썬 최소 구현 |
| 10 | 광고 hostname 설정 칸 `advertisedHost` | **두지 않는다**(2026-11-30). 같은 망 운영에서는 필요 없다. NAT·Docker 에서 필요해지면 그때 더한다(§3.5) |
| 11 | slf4j 1.7 에서 `NonceUtil` 스레드가 `NoSuchMethodError` 로 끝나는 것(§2.4) | 그대로 둔다. 첫 OPC UA 장비 기동 때 까닭을 INFO 로 남긴다. slf4j 2 는 Spring Boot 3 때 함께 |
| 12 | OPC UA 장비당 힙 약 8 MB(§14) | 받아들이고 매뉴얼 메모리 요구에 적는다. 장비 수 상한은 두지 않는다 |
| 13 | 하위 장비를 정하는 방법(§4.5) | 별도 테이블 `opcua_gateway_members`, **FK 없음**(§8.2). 지워진 하위 장비는 행이 남아 `Bad_ConfigurationError` 를 내는 장애 시뮬레이션이 된다 |
| 14 | 하위 노드 NodeId 에 쓰는 이름 | 장비 이름(`Modbus-1.3_100`). 장비 이름이 유일하므로 문제없다 |
| 15 | 하위 장비가 꺼졌을 때·System Error 일 때 | 노드는 두고 `Bad_NoCommunication` / `Bad_CommunicationError`(§6.5) |
| 16 | 하위 노드 Write | 6·7 과 같다. 하위 프로토콜이 쓸 수 있는 target 만 쓰고, 하위 장비의 잠금에 막히면 Good + 로그(§6.6) |

---

## 14. 단계

| 단계 | 내용 | 끝났다고 보는 기준 |
|---|---|---|
| **0. 스파이크** | Milo 1.1.8 추가. 장비 하나를 손으로 띄워 UaExpert 로 본다 | 아래 확인 목록이 모두 답을 가짐. 기존 build·dbTest·testkit 통과 |
| 1. 기본 | `OPC_UA` 프로토콜, None/Anonymous, Simulation = 노드, **게이트웨이 하위 장비 노드(§4.5·§6.5, `readTyped`, `opcua_gateway_members`)**, §2.7 의 표준 서비스(HistoryRead raw 포함), 읽기 전용(§6.6, Simulation Read only), 설정 칸, 검사(Java·JS), ServerData 화면, System Error 5종, §12.1~12.3 | MK119 가 붙어 값을 받는다. 같은 하위 장비 값을 장비 프로토콜과 OPC UA 로 읽어 같다 |
| 2. 품질 | ErrorMode `STATUS`, 에러 편집기, ServerData 품질 열 | §7.3 표의 장애를 만들 수 있다 |
| 3. 보안 | Basic256Sha256 Sign/SignAndEncrypt, 인증서·신뢰 목록, UserName | MK119 가 보안 엔드포인트로 붙는다 |
| 4. 모델 (필요할 때) | 노드 모델(B), NodeSet2 import(C) | — |

0단계 확인 목록. 체크한 것은 2026-11-26 스파이크로 답을 얻었다(§2.5).

- [x] Netty 를 올린 뒤 기존 장비 서버 전부 정상 — 3.0.0 업그레이드에서 testkit 315/315
- [x] Milo 가 서버 인증서 없이 None 엔드포인트로 기동되는가 — 된다
- [x] Value 의 `AttributeFilter.getAttribute` 가 구독 샘플링에도 걸리는가(§6.2) — 걸린다
- [x] Milo 의 Write 처리가 타입 검사를 먼저 하는가(§6.3) — 먼저 한다(`Bad_TypeMismatch`)
- [x] 응답을 버리기·늦추기가 되는가, 요청에서 원격 주소를 얻는가(§7.2) — context 감싸기로 된다
- [x] 리스너만 내렸다 올릴 수 있는가(§7.2 DISCONNECT) — `OpcTcpServerTransport.unbind()`/`bind()` 로 된다
- [x] slf4j 1.7 과 함께 도는가(§2.4) — 된다. `NonceUtil` 스레드 오류 한 번
- [x] DISCARD 로 버린 응답, 특히 Publish 가 서버에 쌓이지 않는가. 에러가 풀릴 때 정리할 길(§7.2) — 쌓이지 않는다. 풀 때 `completeExceptionally` 로 정리
- [x] GARBAGE 무작위 바이트에 클라이언트가 끊고 다시 붙는가(§7.2) — 끊고 0.7초 만에 다시 붙는다
- [x] host `0.0.0.0` 일 때 GetEndpoints 가 돌려주는 URL(§3.3) — 요청 host 에 맞는 것 하나
- [x] 장비 50개 기동 시간과 힙 사용량 — 아래
- [ ] UaExpert 와 MK119 실물로 Browse·Read·Subscribe·Write
- [x] 게이트웨이 노드 수에 따른 힙: cts_std 장비 80대(Simulation 810개)를 하위 장비로 품은 게이트웨이 하나 — +25~32 MB. `historySize` 기본값 1000(§17.3)
- [x] `CtsNamespace.historyRead` 재정의로 HistoryRead raw 가 Milo 클라이언트에 오는가(§6.7) — 온다. ContinuationPoint 로 이어 읽는다(`OpcUaServerTest`)

서버 50개(노드 20개씩)를 한 JVM 에 띄운 결과(스파이크, `logs/upgrade/6-opcua-doc/probe2-results.txt`):

| 항목 | 값 |
|---|---|
| 기동 | 688 ms(서버당 13 ms). 정지 6 ms |
| 힙(GC 뒤 사용량) | 68 → 458 MB, **서버당 약 7.8 MB**. 세션 50개를 더해도 +16 MB |
| 스레드 | 42 → 42. 공유 이벤트 루프·executor 라 장비 수에 따라 늘지 않는다 |
| 접속 | 클라이언트 50개 접속·Read 270 ms, 모두 Good |

힙은 Milo 서버마다 들고 있는 namespace 0 표준 노드(타입 트리 포함) 몫이 대부분이다. OPC UA 장비 100대면 약 800 MB 다.
지금 매뉴얼의 메모리 요구("최소 1 GB, 수백 대면 2 GB")에 OPC UA 장비 수에 따른 문장을 더한다(§13-12).
- [x] bootJar 크기 증가 — 약 17 MB(§2.4)

---

## 15. 건드리는 파일

| 구분 | 파일 |
|---|---|
| 빌드 | `build.gradle`(`milo-sdk-server` 1.1.8, 테스트용 `milo-sdk-client` 1.1.8) |
| enum | `enums/Protocol`(OPC_UA 끝에 추가, `NETTY_PROTOCOLS`), 2단계 `enums/ErrorMode`(STATUS 끝에 추가) |
| 새 클래스 | `io/opcua/OpcUaIOServer`, `OpcUaRuntime`(하위 장비 역색인 포함), `CtsNamespace`(자기 노드·하위 장비 폴더·historyRead), `CtsTransport`, `CtsApplicationContext`, `OpcUaTypes`, `HistoryBuffer`; `io/netty/serverData/OpcUaData`, `ProtocolWritability` |
| 게이트웨이 | `ServerData` 와 프로토콜별 하위 클래스(`readTyped`), `SimulationService.reindexDevice`(게이트웨이에 알림), `DeviceService`·`GroupService`(이름 변경·삭제 때 `OpcUaRuntime` 에 알림) |
| DB | 새 엔터티 `db/bean/OpcUaGatewayMember`(FK 없음) + 저장소, `Simulation`(`read_only`), `DbPortabilityIT` 사례 |
| 실행 | `io/netty/IOServer`(전송 계층 훅을 protected 로), `io/netty/IOServerFactory` |
| 값·칸 | `ServerDataCells`(canonical·normalizeAddress·protocolOf), `ServerData`(`readValueAt`·`applySetServerData` 분기), `DataTypeRules` |
| 검사 | `SimulationTargetValidator`, `DeviceSettingsValidator`, `TestPlanValidator`, `SimulationService`(중복 검사), `ServerDataWriteService`, `ApiController`(`TRANSPORT_PROTOCOLS`) |
| 화면 JS | `cts-device-form.js`, `cts-datatypes.js`, `cts-target-aid.js`, `cts-reg-map.js` |
| 화면 템플릿 | `serverdata.html`, `batchAddDevices.html`, `simulation_editor.html`·`testplan_editor.html`(타입·target 보조가 JS 를 따르는지 확인), `devices.html` |
| 스냅샷 | `web/bean/ServerDataSnapshot` |
| 시험 | §12 의 시험 클래스, `device-settings-cases.json`, `tools/testkit/opcua_min.py`, `scenarios/s28_opc_ua.py` |
| 문서 | `CLAUDE.md`(프로토콜 목록·기동 경로), 이 문서의 구현 기록 |

---

## 16. 이번 범위 밖

- `OPC_AGENT` 는 그대로 둔다.
- 게이트웨이 중첩(OPC UA 장비를 다른 OPC UA 장비의 하위 장비로), 하위 장비별 노드 고르기(하위 Simulation 전부가 노드가 된다).
- Method 호출, Event·Alarms & Conditions, HistoryRead 의 raw 밖 갈래(Processed·AtTime), HistoryUpdate, 배열·구조체·String·DateTime 노드.
- Modbus FC16 이 값을 쓰지 않는 문제(§6.6)는 OPC UA 와 별개로 따로 고친다.
- Discovery Server(LDS) 등록, Reverse Connect.
- `ServerDataValueRules` 의 SI64 범위가 ±2^53 을 넘는 값을 받는 문제는 모든 프로토콜에 해당한다. 따로 고친다.
- slf4j 2·logback 1.4 이전. Spring Boot 3(jakarta, Hibernate 6)와 함께 따로 한다. 그때 §2.4 의 `NonceUtil` 오류가 사라진다.
- Netty 4.2 이전. Milo 가 4.2 로 옮기거나 Netty 4.1 EOL(2027-07-01)이 다가오면 앱과 함께 옮긴다. 둘은 classpath 에 공존할 수 없다.

---

## 17. 구현 기록 (2026-11-30, 1·2단계)

### 17.1 만든 것

| 묶음 | 내용 |
|---|---|
| 실행 | `io/opcua/`: `OpcUaIOServer`(IOServer 상속, Milo 서버), `CtsTransport`(TCP 감싸기·DISCONNECT·붙잡은 응답·연결 수), `CtsApplicationContext`(System Error·markRx·서비스 로그), `CtsNamespace`(ns=2, 묶음 단위 노드 맞추기·폴더·HistoryRead raw), `NodeBinding`·`OwnNodeBinding`·`MemberNodeBinding`, `OpcUaRuntime`(공유 설정·게이트웨이 역색인·지워진 장비 표시), `OpcUaTypes`, `OpcUaNodeIds`(Milo 없이 쓰는 NodeId 규칙), `HistoryBuffer` |
| 값 | `OpcUaData`, `ServerData.readTyped`(+`TypedBytes`: 쓰는 함수에 바이트가 모두 다른 값을 한 번 써 보아 바이트 순서를 알아낸다), `ProtocolWritability`, `ServerData.liveStatuses` |
| DB | `simulations.read_only`, `opcua_gateway_members`(FK 없음, UNIQUE(gateway_id, member_id)), `Device.memberIds`(@Transient, 저장 요청에만) |
| 검사(Java↔JS) | 설정 칸 4개(`DeviceSettingsValidator`↔`cts-device-form.js`, match·notPrefix 규칙 추가), 하위 장비(`memberProblem` 두 쪽, 공용 사례 `memberCases`), target(`SimulationTargetValidator` OPC_UA ↔ `cts-target-aid.js` OPC_UA scheme), 타입(`DataTypeRules.OPC_UA`↔`cts-datatypes.js`), Read only, STATUS(`ErrorValidator.supportsStatus`↔`cts-error-rules.js`) |
| §10.1 집합 | `ServerDataCells.SIMULATION_DEFINED_TARGETS`·`SINGLE_TYPE_TARGETS`. Test Plan A4·A6, REST 쓰기, 중복 노드 검사가 OPC UA 에도 걸린다 |
| 화면 | 장비 편집기(설정 칸·Member devices 다중 선택), 시뮬레이션 편집기·일괄 등록(Read only, `read_only` 열), 장비 일괄 등록(`members` 열: 이미 있는 장비 이름을 쉼표로), 장비 삭제 확인(게이트웨이 알림), Server Data(OPC UA Nodes 카드·Quality 열·하위 장비 줄), 에러 편집기(OPC UA 장비에만 STATUS), Test Plan(노드는 목록에서만) |
| REST | `GET /api/devices/{id}/members`, `GET /api/devices/{id}/gateways`, 장비 저장 본문의 `memberIds` |
| 시험 | `OpcUaServerTest`(Milo 클라이언트 통합 시험 19건), `OpcUaNodeIdsTest`·`OpcUaTypesTest`·`HistoryBufferTest`·`ServerDataReadTypedTest`, 기존 시험에 OPC UA 사례, `DbPortabilityIT` 게이트웨이 테이블·`read_only`, testkit `opcua_min.py`·`s28_opc_ua`(21건) |

### 17.2 설계와 달라진 것

| 자리 | 설계 | 구현 | 까닭 |
|---|---|---|---|
| 읽기 전용 Write 응답(§6.6) | Milo 가 `Bad_NotWritable` | Milo 는 UserAccessLevel 을 먼저 보고 `Bad_UserAccessDenied` 를 낸다. `CtsApplicationContext` 가 WriteResponse 의 그 코드를 `Bad_NotWritable` 로 바꾼다 | 1단계는 Anonymous 하나라 UserAccessLevel = AccessLevel 이다. 사용자 인증(3단계)을 넣으면 이 변환을 다시 본다 |
| 스칼라 노드 IndexRange Write(§2.7) | `Bad_IndexRangeInvalid` | Milo 가 filter 앞에서 `Bad_IndexRangeNoData` | 표준이 허용하는 응답이다. filter 에 IndexRange 가 오지 않는다 |
| Write 의 SourceTimestamp(§2.7) | StatusCode·타임스탬프를 같이 쓰면 `Bad_WriteNotSupported` | StatusCode 가 Good 이 아니면 거절, 타임스탬프는 받고 버린다 | Milo 가 비어 있는 타임스탬프를 now 로 채워 넘겨 클라이언트가 보냈는지 가를 수 없다 |
| 아직 쓴 적 없는 노드 | — | 0, Good, SourceTimestamp 없음 | 다른 프로토콜의 초기 레지스터와 같다 |
| 지워진 하위 장비(§8.2) | — | 장비 삭제(화면·`/device/deleteDevice`)가 Simulation 보다 먼저 "지워짐" 을 표시한다. Simulation 을 하나씩 지우면 노드를 만들 근거가 없어져 노드가 사라진다 | 노드는 등록된 Simulation 이 정한다 |
| 품질 열(2단계) | Server Data 품질 열 | 품질은 잠금과 같은 시간 동안 걸리므로 잠금 알림(`locks`)에 `quality` 를 실어 보낸다. STATUS 에러는 품질을 잠금보다 먼저 건다 | 값이 바뀌지 않는 STATUS(값 비움)도 화면이 알 수 있다 |
| 장비 일괄 등록 `members` | 이름을 쉼표로 | 이미 등록된 장비만. 같은 파일에서 만드는 장비는 고를 수 없다. 내려받는 템플릿(`device_form.xlsx`)에는 열을 더하지 않았다(빈 열 = 하위 장비 없음) | 하위 장비 id 가 저장 순서에 기대지 않게 |
| `historySize` 기본값(§8) | 0단계 측정 뒤 | 1000 | 아래 측정 |

### 17.3 측정·확인

- 게이트웨이 하나가 cts_std 의 장비 80대(OPC_UA·DB 제외, Simulation 810개)를 품을 때 힙: 기동 직후 +32 MB, 60초 뒤(이력이 쌓인 뒤) +25 MB(GC 뒤, jcmd). 지우면 원래대로. 노드 810개.
- `./gradlew build` 297건, `dbTest` 두 DB, JS 사례(장비 설정 54/54, 에러 56/56) 통과. testkit 전체 29개 시나리오: 345건 중 344건 통과(s28 21건 포함). 실패한 s17 은 이번 변경(`GroupService.deleteGroup` 이 지연 로딩 목록을 트랜잭션 밖에서 만짐) 때문이었고, 고친 뒤 s17 을 단독으로 다시 돌려 통과했다.
- 헤드리스 Chrome: 장비 편집기(설정 칸·Member devices), 시뮬레이션 편집기(Read only), Server Data(노드·하위 장비 줄·Quality 열이 STATUS 동안 나왔다가 풀림), 에러 편집기(OPC UA 장비에만 STATUS).
- 남은 0단계 확인: UaExpert·MK119 실물로 Browse·Read·Subscribe·Write(§14).

### 17.4 3단계 보안 (2026-12-01)

| 자리 | 구현 |
|---|---|
| 엔드포인트 | `securityPolicy` 하나만 연다. 보안을 고르면 None 엔드포인트를 두지 않는다 — Milo 가 None 채널의 discovery 서비스(GetEndpoints)는 받아 주므로 클라이언트가 목록을 볼 수 있다. 설계의 "None + 보안" 대신 실제 보안 장비처럼 보안만 두었다 |
| 사용자 | `userName`·`userPassword` 를 두면 UserName 만 받는다. 토큰 정책은 Milo 의 `USER_TOKEN_POLICY_USERNAME`(비밀번호를 서버 인증서로 Basic256Sha256 암호화) — None 엔드포인트에서도 비밀번호가 평문으로 오가지 않는다. 그래서 사용자 인증을 켜면 인증서를 만든다 |
| 인증서 | `OpcUaSecurity`. 보안 엔드포인트나 사용자 인증이 있을 때만 `pki/opcua/<장비 id>/` 에 만든다(`application.pfx`, `trusted/`·`issuer/`·`rejected/`). 자체 서명, SAN 은 applicationUri + 광고 hostname(0.0.0.0 이면 `localhost` 도). 장비 이름·주소·유효기간이 맞지 않으면 다시 만든다. 장비를 지우면 폴더도 지운다 |
| 클라이언트 인증서 | `accept` 는 모두 받고 처음 보는 인증서를 INFO 로 남긴다. `trustList` 는 Milo `DefaultServerCertificateValidator` — 처음 보는 것은 `rejected/` 에 남고, `trusted/certs/` 로 옮기면 폴더 감시가 다시 읽어 받는다 |
| 읽기 전용 응답 변환(§17.2) | 그대로 둔다. 사용자별 권한(역할)을 두지 않아 UserName 에서도 UserAccessLevel = AccessLevel 이다 |
| 인증서 내려받기 | `GET /api/devices/{id}/opcua/certificate?format=der\|pem`(`cts-<장비 이름>.der/.pem`), `…/info`(subject·SHA-1 thumbprint·유효기간·SAN). 장비 편집기의 "Device certificate" 줄. 공개 인증서만 준다 — `application.pfx`(개인키)는 내보내지 않는다. 클라이언트 신뢰 목록(OPC UA PKI `trusted/certs`, Java cacerts, OS 저장소)에 넣는 용도 |
| 받지 않는 것 | Basic128Rsa15, X509 사용자 토큰, 사용자별 권한, 바깥에서 만든 인증서를 장비 인증서로 쓰기 |

확인: `OpcUaSecurityTest`(Milo 클라이언트가 자기 인증서로 SignAndEncrypt·Sign 에 붙음 — GetEndpoints 에 보안 엔드포인트만, 맞는 사용자 통과·틀린 비밀번호·Anonymous 거절, 신뢰 목록 거절 → trusted 로 옮긴 뒤 통과, 장비 이름 변경 시 인증서 갱신), 장비 설정 공용 사례(58/58), testkit s28(보안 장비에 None 세션 `Bad_SecurityPolicyRejected`, 사용자 인증 장비에 Anonymous `Bad_IdentityTokenInvalid`), 헤드리스 Chrome 편집기.
