# BACnet 장비 엔드포인트 — 설계

> 상태: **구현됨 (2026-11-25)**. §5 의 2건은 모두 제안대로 했다. 구현하면서 확인한 것은 §9 에 적었다.
>
> 요청: `0.0.0.0:47808` 은 MK119 가 쓴다. CTS 는 이 포트를 비켜 준다. 가상 BACnet 장비는 각자 포트에 뜬다.
> 주기 I-Am(`BACNET_PERIODIC_IAM_DESIGN.md`)으로 자기 주소를 알리고, MK119 와는 유니캐스트로 통신한다.

---

## 0. 요약

- 장비 편집기의 BACnet host·port 고정(`0.0.0.0:47808`, 읽기 전용)을 없앤다. 다른 프로토콜처럼 직접 넣는다.
- BACnet 도 포트 겹침 검사에 넣는다. 편집기, 일괄 등록, 서버 일괄 검사가 모두 해당한다.
- 47808 은 막지 않는다. CTS 를 MK119 와 다른 서버에서 돌리면 47808 이 맞는 포트다.
- 실행 구조는 바꾸지 않는다. 지금도 장비마다 `IOServer` 가 장비의 host:port 에 따로 바인드한다(§1.1).
- NPDU 에서 SNET·SADR 를 뺐다. 장비마다 로컬 장비로 알린다. MK119 의 패킷을 보고 정했다(§4).
- 주기 I-Am 설계 문서에서 "모든 장비가 47808 을 공유한다"는 전제 위에 쓴 부분을 고친다(§3).

---

## 1. 현황 (코드로 확인한 사실)

### 1.1 실행 구조: 장비마다 소켓이 하나다

`DeviceService.startDevice` → `BACnetService.addDevice` → `IOServerInstances.addServerInstance(device)` 순서로 간다.
다른 Netty 장비와 같은 길이다. `IOServer` 는 UDP 채널을 `device.getHost():device.getPort()` 에 `SO_REUSEADDR` 로 바인드한다.

- 소켓을 여러 장비가 나눠 쓰게 만드는 코드는 없다. "모든 BACnet 장비가 `0.0.0.0:47808` 을 공유한다"는 편집기가
  포트를 47808 로 고정해서 생긴 결과다. 같은 포트에 소켓 여럿이 `SO_REUSEADDR` 로 겹쳐 묶였다.
- 모든 UDP 장비가 `SO_REUSEADDR` 를 켜므로, 포트가 겹쳐도 바인드 오류가 나지 않는다. 그래서 겹침은 검사로만 막을 수 있다.
- 지금 DB 의 BACNET-01~10 은 20601~20610 에 저장되어 있다(BACNET-01 은 47808 이던 것을 고쳤다, §9). testkit 의 BACnet 장비도 15900번대에 뜬다.
  이 장비들은 이미 장비마다 엔드포인트를 따로 가진 채 동작한다.

### 1.2 BACnet 만 다른 것: 요청을 인스턴스로 넘긴다

| 단계 | 위치 | 하는 일 |
|---|---|---|
| 색인 | `BACnetService.bacnetServerMap` | `deviceInstanceId` → `IOServer` |
| 대상 고르기 | `BACnetHandler.resolveTargetInstance` | 요청 NPDU 의 DADR 마지막 바이트. DADR 이 없으면 자기 인스턴스 |
| 넘기기 | `BACnetHandler.forwardToCorrectServer` | 대상이 자기가 아니면 대상 장비의 핸들러에 넘긴다. 대상 장비가 **자기 채널로** 원래 보낸 쪽에 응답한다 |

- 포트가 모두 47808 이던 때는 이것이 장비를 고르는 유일한 길이었다.
- 포트가 다르면 DADR 이 자기 인스턴스인 요청은 받은 소켓에서 끝난다.
- DADR 이 다른 장비를 가리키면, 응답은 요청을 받은 포트가 아니라 **대상 장비의 포트**에서 나간다(§4).

### 1.3 47808 고정이 있는 곳

| 위치 | 지금 |
|---|---|
| `device_editor.html` `applyEndpoint` | BACnet 을 고르면 host 에 `0.0.0.0`, port 에 `47808` 을 넣고 읽기 전용으로 만든다. 다른 프로토콜로 바꾸면 비운다(`endpointForced`) |
| `device_editor.html` 장비 불러오기 | BACnet 이면 저장된 host·port 를 칸에 넣지 않는다. **그래서 20601 장비를 열어 저장하면 47808 로 바뀐다** |
| `device_editor.html` `refreshChecks` | 엔드포인트 상태 줄에 `Every BACnet device shares 0.0.0.0:47808/UDP.` 를 보인다 |
| `device_editor.html` `bindsEndpoint` | BACnet 은 겹침 판정에서 뺀다 |
| `cts-device-form.js` `PROTOCOLS.BACNET.note` | 같은 문구다. 편집기 설정 카드와 일괄 등록 상세 폼에 나온다 |
| `batchAddDevices.html` `bindsEndpoint` | BACnet 행은 host·port 의 형식과 겹침을 모두 보지 않는다. host·port 가 비어도 통과한다 |
| `ApiController.bindsEndpoint` | 같다(서버 일괄 검사) |
| 주석 | `ApiController`(227행, 601–603행), `batchAddDevices.html`(210행), `device_editor.html`(92행) |

단건 저장(`addDevice`·`updateDevice`)에서는 서버가 엔드포인트를 보지 않는다. 겹치면 편집기가 `confirm` 으로 묻는다. 이 방식은 그대로 둔다.

---

## 2. 바꾸는 것

### 2.1 장비 편집기

- `applyEndpoint` 에서 BACnet 고정을 지운다. BACnet 만 쓰던 `endpointForced` 와 그 분기도 같이 지운다.
- 장비를 불러올 때 BACnet 도 저장된 host·port 를 칸에 넣는다.
- `bindsEndpoint(p)` 는 `p !== 'DB'` 만 남긴다.
  - 상태 줄에 다른 프로토콜과 같은 겹침 판정(`Already used by …` / `No other device uses this endpoint.`)이 나온다.
  - 저장할 때 겹치면 다른 프로토콜처럼 `confirm` 으로 묻는다.
- `refreshChecks` 의 BACnet 상태 줄 분기를 지운다.
- 새 장비에서 BACnet 을 고르면 host 는 `0.0.0.0`, port 는 빈 칸이다. 칸의 placeholder 는 §5-1 에서 정한다.

### 2.2 안내 문구

`PROTOCOLS.BACNET.note` 를 바꾼다. 편집기와 일괄 등록 상세 폼이 같은 문구를 쓴다.

```text
지금  BACnet/IP device. Every BACnet device shares 0.0.0.0:47808/UDP.
바꿈  BACnet/IP device on its own UDP port. Set I-Am interval so MK119 can find it.
```

### 2.3 일괄 등록·서버 일괄 검사

- `batchAddDevices.html` 와 `ApiController` 의 `bindsEndpoint` 에서 BACNET 을 뺀다. DB 만 남는다.
- 그러면 BACnet 행도 다른 프로토콜과 같은 규칙을 따른다.
  - host 필수
  - port 는 0–65535 의 정수
  - 기존 장비와 겹치면 `already used by another device`, 파일 안에서 겹치면 `duplicated in file`
- 예전 엑셀 파일의 BACnet 행 중 host·port 가 비었거나, 47808 이 여러 행에 있으면 이제 막힌다. 이것이 의도한 변화다.
- 엑셀 내보내기(`devices.html generateTemplate`)는 장비의 host·port 를 그대로 쓰므로 고치지 않는다.

### 2.4 이미 47808 을 나눠 쓰는 장비

다른 설치본에는 BACnet 장비 여럿이 47808 로 저장되어 있을 수 있다.

- 기동 마이그레이션은 하지 않는다. 포트를 대신 골라 줄 수 없기 때문이다.
- 실행은 지금과 같다. 겹쳐 바인드되고, 요청은 DADR 로 넘어간다.
- 편집기로 열면 상태 줄에 `Already used by …` 가 보이고, 저장할 때 `confirm` 으로 묻는다. 포트는 사용자가 바꾼다.
- 일괄 등록에서는 기존 장비와 포트가 겹치는 새 행이 막힌다.

### 2.5 그대로 두는 것

| 항목 | 까닭 |
|---|---|
| `IOServer`, `BACnetService`, `bacnetServerMap`, `forwardToCorrectServer` | 이미 장비마다 따로 바인드한다(§1.1). 넘기는 길은 §4 에서 패킷을 본 뒤 정한다 |
| Who-Is 응답의 목적지(`broadcast:47808`) | MK119 의 Who-Is 는 47808 로 가므로 CTS 에 닿지 않는다. 장비 포트로 직접 온 Who-Is 에는 지금처럼 답한다 |
| I-Am 수신 무시(주기 I-Am 설계 §4) | 47808 에 바인드한 장비에는 여전히 필요하다. CTS 를 다른 서버에서 돌리는 경우가 그렇다 |

---

## 3. 주기 I-Am 설계 문서에서 고칠 곳

`BACNET_PERIODIC_IAM_DESIGN.md` 의 다음 부분을 고친다.

| 절 | 지금 | 고친 뒤 |
|---|---|---|
| 머리말·§0 | 왜 주기 I-Am 이 필요한지 적혀 있지 않다 | MK119 가 47808 을 쓰므로 CTS 는 Who-Is 를 받지 못한다. 그래서 주기 I-Am 으로 장비 주소(IP:포트)를 알린다. iAmInterval 을 비운 장비는 MK119 가 찾지 못하며, 이것은 받아들인다 |
| §0 다섯째 항목, §4 | 브로드캐스트가 같은 PC 의 BACnet 장비 소켓으로 되돌아온다. 장비들은 모두 그 소켓을 공유한다 | CTS 장비가 47808 에 바인드한 경우에만 생긴다. 기본 구조(장비마다 자기 포트)에서는 생기지 않는다 |
| §3.4 | 편집기에서 만든 BACnet 장비는 47808 로 고정되어 있다 | 소스 포트는 장비 포트다. MK119 는 이 포트를 장비 주소로 배운다 |
| §9 "장비 포트" 행 | 47808 공유는 편집기로 만든 장비에만 맞다 | 이 문서에서 고쳤다고 적는다 |

---

## 4. NPDU: 패킷을 보고 정한다

> **결정 (2026-11-25): SNET·SADR 를 뺀다.** 아래 "문제인 경우"가 실제로 생겼다(§4.1).

예전 I-Am 의 NPDU 에는 SNET 2 와 SADR(`00 00 00 00 00` + 인스턴스 하위 1바이트)가 들어 있다. 이것은 "네트워크 2 의 원격 장비"라는 뜻이다.
받은 쪽은 출발지 IP:포트를 네트워크 2 로 가는 라우터로 여길 수 있다.

MK119 가 주기 I-Am 을 받은 뒤 보내는 요청을 잡아서 본다.

| 볼 것 | 문제없는 경우 | 문제인 경우 |
|---|---|---|
| 요청의 목적지 포트 | 장비마다 그 장비의 포트로 간다 | 한 포트로 몰린다. 예: 마지막으로 I-Am 을 보낸 장비의 포트 |
| 요청의 NPDU | DNET 2, DADR 은 대상 인스턴스 | — |
| 넘긴 응답 | — | 요청이 한 포트로 몰리면, 응답은 대상 장비의 포트에서 나간다(§1.2). 목적지 포트와 응답 출발 포트가 다를 때 MK119 가 그 응답을 받는지 본다 |

- 잡는 방법: MK119 와 CTS 장비 2대 이상을 쓴다. 장비들은 포트를 다르게 하고 iAmInterval 을 켠다.
  MK119 가 도는 PC 에서 `tcpdump -n -X 'udp and (port 47808 or portrange 20601-20610)'` 처럼 잡는다.
- 결정 후보:
  - **그대로 둔다.** 문제없는 경우에 해당한다.
  - **SNET·SADR 를 뺀다.** 장비마다 로컬 장비가 되어 순수 유니캐스트로 통신한다.
    - SADR 1바이트 때문에 인스턴스 255 초과에서 겹치는 문제(주기 I-Am 설계 §5)도 같이 사라진다.
    - DADR 이 없는 요청은 지금도 자기 인스턴스로 처리하므로 디코더는 그대로 동작한다.
    - Who-Is 응답도 같은 NPDU 를 써야 하므로 같이 바꾼다.

### 4.1 확인한 것과 바꾼 것 (2026-11-25)

MK119(BACnet4J 5.0.2)에 BACNET-01~10 을 등록했더니 1번만 되고 2~10번은 timeout 이 났다. 패킷 캡처 결과는 이렇다.

```text
47808 → 20601   요청 (DNET 2, DADR 00..02)   ← 처음 I-Am 을 보낸 20601 을 네트워크 2 의 라우터로 고정
20602 → 47808   응답 (SNET 2, SADR ..02)     ← forwardToCorrectServer 가 대상 장비 채널로 응답
```

- BACnet4J 는 네트워크 2 에서 온 첫 NPDU 의 출발지 IP:포트를 그 네트워크의 라우터로 등록하고, 그 뒤로 바꾸지 않는다.
  네트워크 2 의 모든 장비 요청이 그 포트 하나로 간다.
- 응답을 짝짓는 키는 출발지 IP:포트까지 비교한다. 요청은 20601 로 갔는데 응답이 20602 에서 오면 버린다.
- 넘긴 요청을 받은 채널로 응답하게 고치는 길도 있었다. 하지만 그러면 장비 하나가 모든 장비의 라우터가 된다.
  그 장비를 끄거나 지우거나 그 장비에 에러를 걸면, MK119 를 재시작할 때까지 나머지 장비도 끊긴다.
  장비마다 자기 포트를 갖는 구조(§2)와도 맞지 않는다.

바꾼 것:

- `BACnetByteBufUtils.writeBACnetNPDU` 가 `01 00`(version 1, control 0x00)만 쓴다. I-Am, Who-Is 응답,
  ReadProperty·RPM·WriteProperty 응답, Error 가 모두 이 함수를 쓴다.
- 클라이언트는 장비를 I-Am 을 보낸 IP:포트의 로컬 장비로 등록하고, 요청을 DADR 없이 장비 포트로 직접 보낸다.
  응답은 요청을 받은 소켓에서 나간다.
- DADR 이 있는 요청을 넘기는 길(`resolveTargetInstance`, `forwardToCorrectServer`)은 그대로 둔다.
- 반영한 뒤에는 MK119 에서 BACnet 장비를 다시 등록하거나 MK119 를 재시작해야 한다. 예전 주소(`Address(2, …)`)를 기억하고 있기 때문이다.
- 한계: 여러 장비가 한 포트를 나눠 쓰는 구성에서는 장비를 고를 수 없다. §2 에서 버린 구성이다.

---

## 5. 정할 것

| # | 항목 | 제안 | 다른 안 |
|---|---|---|---|
| 1 | BACnet port 칸의 placeholder | `Port`(기본 포트를 보이지 않음). MK119 와 같은 PC 에서는 47808 을 쓸 수 없기 때문이다 | `Default 47808`. 다른 프로토콜처럼 표준 포트를 보인다 |
| 2 | 47808 을 넣었을 때 | 아무것도 보이지 않는다. 다른 서버에서 돌릴 수 있다 | 상태 줄에 막지 않는 안내를 보인다. 예: `MK119 on this PC uses 47808.` |

---

## 6. 단계와 확인

| 단계 | 일 | 확인 |
|---|---|---|
| 1 | 편집기·안내 문구(§2.1–2.2) | 헤드리스 Chrome 으로 본다. 장비는 **열기만 하고 저장하지 않는다**. 아래 표 |
| 2 | 일괄 등록·서버 검사(§2.3) | testkit `s12_device_rules` 에 사례를 더한다. 일괄 등록 화면의 JS 표시는 헤드리스 Chrome 으로 본다 |
| 3 | 문서(§3, `BATCH_DEVICE_SETTINGS_DESIGN.md` 52행) | 읽어서 확인 |
| 4 | 회귀 | `./gradlew build`. BACnet 을 쓰는 시나리오 `s09 s19 s21 s26 s27`, 그리고 `s12` |

### 6.1 편집기 확인

| 케이스 | 입력 | 기대 |
|---|---|---|
| 새 장비 | Add device 에서 BACnet 을 고른다 | host `0.0.0.0`, port 빈 칸, 둘 다 편집할 수 있음. 안내 문구는 §2.2 |
| 기존 장비 | BACNET-02 를 연다 | port 가 `20602` 로 보인다(지금은 47808) |
| 겹침 | 새 장비 port 에 `20602` 를 넣는다 | 상태 줄 `Already used by BACNET-02 …` |
| 안 겹침 | port 에 쓰지 않는 번호를 넣는다 | 상태 줄 `No other device uses this endpoint.` |
| 프로토콜 바꿈 | BACnet → Modbus → BACnet | 넣은 host·port 가 그대로 남는다 |

### 6.2 일괄 검사 사례 (`POST /api/device/batchValidate`)

| 케이스 | 행 | 기대 |
|---|---|---|
| port 비움 | BACNET, port 없음 | `Invalid port.` |
| 기존 장비와 겹침 | BACNET, 미리 만든 `ZZTMP_` BACnet 장비와 같은 포트 | `… already used by another device` |
| 파일 안 겹침 | BACNET 두 행, 같은 포트 | 둘째 행 `… duplicated in file` |
| 정상 | BACNET, 쓰지 않는 15900번대 포트 | 문제 없음 |

---

## 7. 건드리는 파일

```text
MK119CommunicationTestSuite/src/main/resources/templates/device_editor.html
MK119CommunicationTestSuite/src/main/resources/static/js/cts-device-form.js
MK119CommunicationTestSuite/src/main/resources/templates/batchAddDevices.html
MK119CommunicationTestSuite/src/main/java/com/onionsoftware/mk119/commtestsuite/web/ApiController.java
tools/testkit/scenarios/s12_device_rules.py
docs/BACNET_PERIODIC_IAM_DESIGN.md
docs/BATCH_DEVICE_SETTINGS_DESIGN.md
```

---

## 8. 이번 범위 밖 (같은 코드에서 본 것)

| 항목 | 내용 |
|---|---|
| 인스턴스 중복 | `deviceInstanceId` 가 같은 장비가 둘이면 `bacnetServerMap` 에서 나중 장비가 앞 장비를 덮는다. 이를 막는 검사는 없다 |
| 설명서 | `cts_manual_fresh.md` 에 47808 을 공유한다는 문구가 있다(24·53·192·954행) |
| 화면 예시 | `SELECTOR_OVERHAUL_PLAN.md` 173행의 그림에 `0.0.0.0:47808` 이 있다 |

---

## 9. 구현 기록 (2026-11-25)

| 항목 | 내용 |
|---|---|
| §5 결정 | 1번 placeholder 는 `Port`. BACnet 은 `PROTOCOLS` 에 기본 포트가 없으므로 따로 고칠 것이 없었다. 2번은 안내를 넣지 않았다 |
| BACNET-01 | DB 에서 47808 로 저장되어 있었다. 고치기 전 편집기로 열어 저장하면서 바뀐 것으로 보인다(§1.3 둘째 행). §6.1 의 "기존 장비" 케이스는 BACNET-02 로 봤다. 그 뒤 사용자 요청으로 20601 로 고쳤다(2026-11-25). 20601 에 바인드되고 Who-Is 를 받는 것을 확인했다 |
| 편집기 확인 | 헤드리스 Chrome. 새 장비(host `0.0.0.0`, port 빈 칸·placeholder `Port`, 둘 다 편집 가능, 안내 문구 §2.2), 20602 → `Already used by BACNET-02 (0.0.0.0:20602/UDP).`, 15999 → `No other device uses this endpoint.`, BACnet → Modbus → BACnet 에서 host·port 유지, BACNET-02 를 열면 20602 |
| 일괄 등록 JS | 화면의 `validateDeviceRow` 를 직접 불러 §6.2 의 네 사례가 서버와 같은 문구를 내는 것을 확인했다 |
| testkit | `s12_device_rules` 에 §6.2 사례 4개를 더했다. BACnet 장비는 15942, 파일 행은 15943, 인스턴스는 65012–65014 를 쓴다 |
| 회귀 | `./gradlew build` 통과, JXA 39/39, testkit `s09 s12 s19 s21 s26 s27` 89/89 |
| NPDU(§4.1) | `BACnetIAmTest` 10/10, testkit `s09 s12 s19 s21 s27` 78/78. s27 에 "장비 포트로 보낸 ReadProperty 가 같은 포트에서 NPDU `01 00` 으로 응답" 사례를 더했다. 실제 BACNET-01·02·10 도 각자 포트에서 응답한다 |
