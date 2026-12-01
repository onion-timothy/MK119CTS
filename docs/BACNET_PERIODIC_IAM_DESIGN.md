# BACnet 주기 I-Am — 설계

> 상태: **구현됨 (2026-11-24)**. §6 의 4건은 모두 제안대로 했다. 구현하면서 확인·변경한 것은 §9 에 적었다.
>
> 요청: BACnet 장비가 Who-Is 를 받지 않아도 I-Am 을 주기적으로 브로드캐스트한다. 켜고 끄는 설정은
> 장비의 Communication Settings 에 둔다.
>
> 까닭: 같은 PC 에서는 MK119 가 `0.0.0.0:47808` 을 쓴다. CTS 의 가상 장비는 각자 다른 포트에 뜨므로
> MK119 가 47808 로 보내는 Who-Is 를 받지 못한다. 그래서 장비가 먼저 I-Am 을 보내 자기 주소(IP:포트)를 알리고,
> 그 뒤로는 MK119 와 유니캐스트로 통신한다. 장비 엔드포인트는 `BACNET_DEVICE_ENDPOINT_DESIGN.md` 를 본다.

---

## 0. 요약

- BACnet 설정에 **I-Am interval**(초)을 더한다. 비우거나 0 이면 끈다. 켤 때 범위는 1–3600 이다.
  끈 장비는 MK119 가 찾지 못한다. 이것은 받아들인다.
- 장비의 UDP 채널이 열리면 그 채널의 이벤트 루프에서 I-Am 을 보낸다. 첫 전송은 0–2초 지터 뒤에 하고,
  그 뒤로는 주기마다 보낸다. 채널이 닫히거나 장비가 멈추면 같이 멈춘다. 새 스레드는 만들지 않는다.
- 패킷은 지금 Who-Is 응답으로 나가는 I-Am 과 같다. BVLC 함수만 `Original-Broadcast-NPDU`(0x0b)로 바꾼다.
- 활성 System Error 가 있는 동안에는 보내지 않는다.
- **I-Am 수신은 Rx 로 세지 않는다**(§4). 브로드캐스트는 같은 PC 에서 47808 에 바인드한 소켓으로 되돌아온다.
  CTS 장비가 47808 에 뜬 경우(MK119 와 다른 서버에서 돌릴 때)에는 이렇게 하지 않으면 실제 클라이언트가 없어도
  대시보드의 Last RX 가 계속 새로 찍힌다.
- 설정 칸은 장비 편집기·일괄 등록·서버 검사가 같은 코드를 쓴다. 칸 하나를 더하면 세 곳이 같이 바뀐다.

---

## 1. 현황 (코드로 확인한 사실)

### 1.1 Who-Is → I-Am

| 단계 | 위치 | 하는 일 |
|---|---|---|
| 수신 | `io/netty/decoder/udp/BACnetDecoder` | Unconfirmed `Who-Is`(0x08)를 `BACnetWhois` 로 만든다. 응답 주소를 설정의 `broadcast` 와 47808(`0xbac0`)로 바꿔 둔다 |
| 응답 | `io/netty/handler/BACnetHandler.generateBuffer` | `BACnetWhois.encodeBACnetIAmDeviceResponse(device)` 로 I-Am 을 만든다 |
| 전송 | `io/netty/handler/MkHandler.transmit` | System Error 를 적용한 뒤 `DatagramPacket(buf, sender)` 로 보낸다. TX 패킷 로그를 남기고 `txCounter` 를 올린다 |

- 받은 I-Am(0x00)은 디코더가 버린다. 응답하지 않는다.
- UDP 채널은 `SO_BROADCAST` 가 켜진 채로 열린다(`IOServer.run`, UDP 분기).

### 1.2 I-Am 패킷 (지금 인코더가 만드는 것)

| 부분 | 내용 | 값 |
|---|---|---|
| BVLC | Type, Function, Length | `0x81`, **`0x0a` Original-Unicast-NPDU**, 전체 길이 |
| NPDU | Version, Control | `0x01`, `0x00`(로컬 장비). 처음에는 `0x08` 에 SNET 2·SADR(인스턴스 하위 1바이트)를 넣었다. 2026-11-25 에 뺐다(`BACNET_DEVICE_ENDPOINT_DESIGN.md` §4.1) |
| APDU | Type·Service | Unconfirmed-Request, I-Am(`0x00`) |
| | I-Am Device Identifier | `device,<deviceInstanceId>` |
| | Max APDU Length Accepted | 1476 |
| | Segmentation Supported | 0 (segmented-both) |
| | Vendor ID | 0x0278 (632) |

주기 I-Am 도 Who-Is 응답과 **같은 NPDU** 를 써야 클라이언트가 Who-Is 로 알게 된 것과 같은 주소로 장비를 등록한다.
처음 설계 때는 장비들을 "네트워크 2 의 원격 장비"로 보이게 했고, DADR 마지막 바이트로 대상 장비를 골랐다.
지금은 장비마다 로컬 장비로 알린다(`BACNET_DEVICE_ENDPOINT_DESIGN.md` §4.1).

### 1.3 설정 칸

| 키 | 화면 | 규칙 |
|---|---|---|
| `deviceInstanceId` | Device instance | 정수 1–65536, 필수 |
| `broadcast` | Broadcast address | 필수. 형식 검사는 없다(사례 표에 `"x"` 가 통과하는 사례가 있다) |

- 칸 정의는 `static/js/cts-device-form.js` 의 `SETTINGS.BACNET` 이다. 서버는 `DeviceSettingsValidator.SETTINGS` 이고 문구까지 같다.
- 일괄 등록(`batchAddDevices.html`)도 같은 칸 조각(`fragments/device-form :: settings`)과 `CtsDeviceForm` 을 쓴다.
- 지금은 모든 칸이 필수다. 비어 있으면 `<Label> cannot be empty.` 가 나온다.

### 1.4 장비 수명

- 장비를 저장하면 `DeviceService.updateDevice` 가 멈췄다가 다시 띄운다. 그래서 주기를 바꾸면 새 채널에 새 주기가 붙는다.
- 멈출 때 `IOServer.stopServer` 가 스레드를 interrupt 한다. 그러면 `closeFuture().sync()` 가 끝나고 `bossGroup` 이 내려간다.
  이 이벤트 루프에 걸린 예약 작업도 이때 같이 취소된다.
- UDP 장비는 채널 하나에 핸들러 하나다. `BACnetHandler.channelActive` 는 바인드가 끝났을 때 한 번 불린다.

### 1.5 I-Am 수신이 남기는 것

`MkUDPDecoder.decode` 는 BACnet 해석보다 **먼저** 다음 세 가지를 한다.

1. `rxCounter++`
2. `IOServer.markRx()`: 대시보드 Last RX 와 No traffic 판정에 쓴다.
3. RX 패킷 로그

그래서 같은 PC 의 다른 BACnet 장비가 보낸 I-Am 도 지금 Rx 로 세어진다. 주기 I-Am 을 켜면 이 일이 주기마다 생긴다(§4).

---

## 2. 설정 칸

### 2.1 칸

| 항목 | 값 |
|---|---|
| 키 | `iAmInterval` |
| 라벨 | `I-Am interval` |
| 칸 id | `bac-iam` |
| placeholder | `Seconds. Blank or 0 = off` |
| 규칙 | 비어 있으면 통과(끔). 값이 있으면 정수 0–3600 |
| 문구 | `I-Am interval must be a whole number from 0 to 3600.` |
| 저장 모양 | 글자(`"30"`, `"0"`, `""`). 슬라이더 칸이 아니라서 `forSave` 가 `String(v)` 로 저장한다 |

배치는 BACnet 칸의 둘째 줄 `col-6` 이다. 첫 줄은 지금처럼 Device instance · Broadcast address 다.

### 2.2 빈 칸 허용 — `optional`

지금 칸들은 모두 필수라서 빈 칸을 허용하는 표시가 없다. Java·JS 에 같은 플래그를 하나 더한다.

```text
JS   { key: 'iAmInterval', id: 'bac-iam', label: 'I-Am interval', min: 0, max: 3600, optional: true }
Java new Field("iAmInterval", "I-Am interval").range(0, 3600).optional()
```

`problemOf` 는 빈 값이고 `optional` 이면 바로 `null` 을 돌려준다. 나머지 검사는 그대로다.

빈 칸을 허용하는 까닭은 다음과 같다.

- 지금 있는 BACnet 장비에는 이 키가 없다. 필수로 만들면 편집기에서 열 때마다 오류가 나고, 예전 엑셀 파일도 일괄 등록에서 막힌다.
- 빈 칸 = 끔으로 두면 기동 마이그레이션이 필요 없다.

다른 안은 필수 칸으로 두고 기본값 0 을 넣는 것이다. 이 경우 `BootMigrations` 에 기존 BACnet 장비의 설정에 `"iAmInterval": "0"` 을 넣는 단계가 필요하다.
이 안은 고르지 않았다.

### 2.3 같이 고칠 곳

| 무엇 | 파일 |
|---|---|
| 칸 마크업 | `templates/fragments/device-form.html` (BACnet 블록) |
| 칸 정의·`optional` | `static/js/cts-device-form.js` |
| 서버 검사·`optional` | `db/service/DeviceSettingsValidator.java` |
| 공용 사례 | `src/test/resources/device-settings-cases.json` |

일괄 등록 화면과 엑셀 내보내기(`devices.html generateTemplate`)는 고치지 않아도 따라온다. 둘 다 위 공용 코드와 설정 JSON 을 그대로 쓰기 때문이다.

추가할 사례:

| 사례 | `iAmInterval` | 기대 |
|---|---|---|
| 키 없음 | (없음) | 문제 없음 |
| 빈 글자 | `""` | 문제 없음 |
| 0 | `"0"` | 문제 없음 |
| 상한 | `3600` | 문제 없음 |
| 넘침 | `3601` | `I-Am interval must be a whole number from 0 to 3600.` |
| 소수 | `1.5` | 같은 문구 |
| 음수 | `"-1"` | 같은 문구 |
| 글자 | `"abc"` | 같은 문구 |

---

## 3. 동작

### 3.1 시작과 멈춤

`BACnetHandler` 에 다음을 더한다.

- `channelActive(ctx)`
  - `super.channelActive` 를 먼저 부른다.
  - 주기 `n` 을 읽어 `n > 0` 이면 `ctx.executor().scheduleAtFixedRate(this::broadcastIAm, jitter, n 초)` 를 걸고 `ScheduledFuture` 를 쥔다.
- `channelInactive(ctx)`: 쥔 작업을 취소한다. DISCONNECT 로 채널을 닫은 경우도 여기로 온다.

장비를 멈출 때는 이벤트 루프가 내려가면서 예약 작업도 취소된다(§1.4). 그래서 `BACnetService.removeDevice` 는 고치지 않는다.

주기를 읽는 규칙은 다음과 같다. 비었거나 없거나 정수가 아니거나 0 이하면 끈다. 검사를 지난 값만 저장되지만,
DB 를 직접 고친 경우에도 기동이 막히지 않게 한다.

### 3.2 첫 전송과 주기

- 첫 전송은 채널이 열린 뒤 **0–2초 사이 무작위** 시각에 한다. BACnet 장비는 켜질 때 I-Am 을 알리는 것이 관례다.
  지터를 두는 까닭은 기동할 때 BACnet 장비 여럿이 한꺼번에 뜨면서 같은 순간에 몰려 보내지 않게 하려는 것이다.
  범위는 시뮬레이션의 `JitteredTrigger` 와 같다.
- 그 뒤로는 `scheduleAtFixedRate` 로 `n` 초마다 보낸다.
- `scheduleAtFixedRate` 는 작업이 예외를 던지면 다음 실행을 멈춘다. 그래서 `broadcastIAm` 본문 전체를 try/catch 로 감싼다.

### 3.3 패킷

- I-Am 인코딩을 `BACnetWhois` 에서 떼어 정적 메서드로 만든다. 예: `BACnetIAm.encode(int instance, byte bvlcFunction)`.
  - Who-Is 응답은 지금처럼 `0x0a` 로 이 메서드를 부른다. 바이트는 바뀌지 않는다.
  - 주기 I-Am 은 `BACNET_BVLC_FUNCTION_ORIGINAL_BROADCAST_NPDU`(0x0b)로 부른다. 이 상수는 `BACnetConstants` 에 이미 있다.
- NPDU·APDU 는 §1.2 와 같다.

### 3.4 보내는 곳

- 목적지는 `new InetSocketAddress(설정 broadcast, 47808)` 이다.
- 보내기는 `ctx.writeAndFlush(new DatagramPacket(buf, 목적지))` 로 직접 한다.
- 핸들러의 `sender` 필드는 건드리지 않는다. 같은 이벤트 루프에서 도는 요청 처리가 그 값을 응답 주소로 쓴다.
- 소스 포트는 장비가 바인드한 포트다. MK119 는 이 포트를 장비 주소로 배워 그리로 요청을 보낸다.
- `broadcast` 값이 주소로 풀리지 않거나 전송이 실패할 수 있다. 이때는 경고를 한 번만 남기고, 다시 성공하면 그 사실을 남긴다.
  주기마다 같은 경고를 쌓지 않는다.

### 3.5 System Error 와의 관계

전송 시각에 `IOServer.getActiveSystemError()` 가 있으면 그 회차를 건너뛴다. 예약은 그대로 두고, 에러가 풀린 뒤의 다음 회차에 보낸다.

| 모드 | 동작 | 까닭 |
|---|---|---|
| DISCARD | 건너뜀 | 응답을 버리는 상태와 맞춘다 |
| TIMEOUT | 건너뜀 | `transmit()` 를 쓰면 이벤트 루프에서 `Thread.sleep` 을 하게 되고, 그 동안 이 장비의 다른 응답도 멈춘다 |
| GARBAGE | 건너뜀 (§6-2) | 쓰레기 바이트를 브로드캐스트로 보내면 같은 망의 모든 BACnet 장비가 받는다 |
| DISCONNECT | 채널이 닫혀 멈춘다 | §3.1 의 `channelInactive` |

SIMULATION 모드 에러는 System Error 가 아니므로 영향이 없다.

### 3.6 로그와 통계

- 장비의 Packet log 가 켜져 있으면 `ByteBufUtils.writeTXPacketLog` 로 TX 를 남긴다.
- `txCounter` 를 올린다. 세션 화면의 Tx 는 "보낸 패킷 수"이고, 주기 I-Am 도 실제로 보낸 패킷이다.

---

## 4. 자기 I-Am 되받기

브로드캐스트 주소의 47808 로 보낸 패킷은 같은 PC 에서 `0.0.0.0:47808` 에 바인드한 소켓으로도 돌아온다.
CTS 의 BACnet 장비가 47808 에 바인드했다면(MK119 와 다른 서버에서 돌릴 때), 장비 하나가 보낸 I-Am 을
47808 에 뜬 BACnet 장비 모두가 받는다. 기본 구조(장비마다 자기 포트, MK119 가 47808)에서는 생기지 않는다.
되돌아오는지는 OS 마다 다를 수 있으니 구현할 때 macOS 에서 실제로 확인한다.

지금도 Who-Is 응답이 같은 길로 되돌아오지만, Who-Is 가 올 때만 생긴다. 주기 I-Am 을 켜면 이런 결과가 된다.

- 장비 M 대가 주기 n 초로 보내면, 장비마다 n 초에 M 번 Rx 가 생긴다.
- 대시보드 Last RX 가 늘 새로워진다. 클라이언트가 실제로 폴링하는지 알 수 없게 된다.
- 장비마다 RX 패킷 로그에 남의 I-Am 이 쌓인다.

**제안: I-Am 은 수신으로 치지 않는다.**

- `BACnetDecoder.decode` 첫머리에서, `super.decode` 를 부르기 **전에** 이 패킷이 I-Am 인지 본다.
  - `getByte(index)` 처럼 readerIndex 를 옮기지 않는 읽기로 BVLC·NPDU 길이를 건너뛰고 APDU 첫 두 바이트를 본다.
  - I-Am 이면 버퍼를 비우고 끝낸다. `rxCounter`·`markRx`·RX 로그 모두 생기지 않는다.
- 우리 장비의 I-Am 만이 아니라 **모든 I-Am** 을 이렇게 다룬다. 지금도 I-Am 에는 응답하지 않는다. 대시보드의 수신은
  "클라이언트가 이 장비에 보낸 것"을 뜻하는데, 다른 실물 장비의 I-Am 은 여기에 들지 않는다.
- 이 변경은 주기 I-Am 을 끈 장비에도 적용된다. 지금 남의 I-Am 이 Rx 로 세어지던 것이 사라진다.

---

## 5. 이번 범위 밖 (같은 코드에서 본 것)

코드를 읽어서 확인한 것이다. 실행해서 확인하지는 않았다.

| 항목 | 내용 | 위치 |
|---|---|---|
| Who-Is 범위 high limit | 두 번째 값을 `setDeviceInstanceRangeLowLimit` 으로 넣는다. high 가 -1 로 남아 범위가 있는 Who-Is 에 응답하지 않는다 | `BACnetDecoder` Who-Is 분기 |
| Who-Is 범위 비교 | `instance < high` 다. 규격은 경계를 포함한다(`<=`) | `BACnetWhois.encodeBACnetIAmDeviceResponse` |
| Who-Is 응답 BVLC | 브로드캐스트 주소로 보내면서 `0x0a`(Unicast)로 표시한다 | 같은 메서드 |
| SADR 1바이트 | NPDU SADR 과 DADR 판별이 인스턴스의 하위 1바이트만 쓴다. 인스턴스가 255 를 넘으면 겹친다(예: 300 → 44). 설정 범위는 1–65536 이다. **SADR 은 2026-11-25 에 없앴다.** DADR 판별은 DADR 이 있는 요청에만 남는다 | `BACnetByteBufUtils.writeBACnetNPDU`, `BACnetHandler.resolveTargetInstance` |
| UDP DISCONNECT 복구 | DISCONNECT 가 UDP 채널을 닫으면 `IOServer.run` 의 UDP 분기가 끝나고 `bossGroup` 이 내려간다. `rebindPort` 는 TCP(`serverBootstrap`)만 다시 연다. 그래서 에러가 풀려도 장비가 다시 뜨지 않는 것으로 보인다 | `IOServer` |

앞의 둘은 §3.3 에서 I-Am 인코딩을 떼어낼 때 같은 파일을 고치게 된다. 같이 고칠지는 §6-4 에서 정한다.

---

## 6. 정할 것

| # | 항목 | 제안 | 다른 안 |
|---|---|---|---|
| 1 | 설정 범위 | 비움·0 = 끔, 1–3600초 | 상한을 더 크게. 필수 칸 + 기본값 0 + 기동 마이그레이션(§2.2) |
| 2 | System Error 중 | 모든 모드에서 건너뜀 | GARBAGE 일 때 쓰레기 바이트를 브로드캐스트 |
| 3 | I-Am 수신 | 모든 I-Am 을 Rx·Last RX·RX 로그에서 뺀다 | 우리 장비가 보낸 I-Am 만 뺀다(소스 주소나 SADR 로 판별) |
| 4 | Who-Is 범위 버그 두 건 | 이번에 같이 고친다 | 따로 고친다 |

---

## 7. 단계와 확인

| 단계 | 일 | 확인 |
|---|---|---|
| 1 | 설정 칸·`optional`·사례(§2) | `./gradlew test --tests '*DeviceSettingsValidatorTest'`, `tools/check-device-settings.sh` |
| 2 | I-Am 인코딩 분리(§3.3). §6-4 가 "같이"면 범위 버그도 고친다 | 새 JUnit 으로 바이트를 고정한다. Who-Is 응답 바이트가 분리 전과 같은지(0x0a), 주기용은 BVLC 둘째 바이트만 0x0b 인지 본다 |
| 3 | 주기 전송(§3.1–3.6) | 단계 5 의 시나리오 |
| 4 | I-Am 수신 무시(§4) | 단계 5 의 시나리오. macOS 에서 브로드캐스트가 되돌아오는지 실제로 본다 |
| 5 | testkit `s27_bacnet_iam` | 아래 |
| 6 | 화면 확인 | 헤드리스 Chrome 으로 편집기·일괄 등록 상세 폼에 칸이 보이고 오류 표시가 붙는지 본다 |

### 7.1 testkit 시나리오 `s27_bacnet_iam`

- 장비는 `ZZTMP_BACNET_IAM`, 프로토콜 BACNET, 포트 15900번대로 만든다. `broadcast` 는 `127.0.0.1` 로 둔다.
  - 이렇게 하면 I-Am 이 `127.0.0.1:47808` 유니캐스트로 오고, 같은 망의 다른 장비에는 나가지 않는다.
- 시험 쪽 소켓은 `127.0.0.1:47808` 에 `SO_REUSEADDR`·`SO_REUSEPORT` 로 바인드한다.
  - `0.0.0.0` 보다 구체적인 바인드라서 유니캐스트를 이 소켓이 받는다. 구현할 때 실제로 확인한다.

| 케이스 | 입력 | 기대 |
|---|---|---|
| 꺼짐 | `iAmInterval` 비움 | 5초 동안 I-Am 없음 |
| 켜짐 | `iAmInterval` = 2 | 7초 안에 3개 이상. 간격 2초 ± 0.5초 |
| 패킷 | 위에서 받은 것 | BVLC `81 0b`, Device Identifier 의 인스턴스가 설정과 같음, NPDU 는 Who-Is 응답과 같음 |
| 주기 변경 | 4 로 저장 | 저장 뒤 간격 4초 ± 0.5초 |
| System Error | DISCARD 10초 | 에러 동안 I-Am 없음. 풀린 뒤 다시 옴 |
| 수신 무시 | 시험 쪽에서 장비 포트로 I-Am 하나를 보냄 | 장비의 Rx 수와 대시보드 Last RX 가 바뀌지 않음 |
| Who-Is 응답 | Who-Is 를 보냄 | 지금처럼 I-Am(0x0a)이 옴 |

---

## 8. 건드리는 파일

```text
src/main/resources/templates/fragments/device-form.html
src/main/resources/static/js/cts-device-form.js
src/main/java/.../db/service/DeviceSettingsValidator.java
src/test/resources/device-settings-cases.json
src/main/java/.../io/netty/packet/bacnet/BACnetIAm.java          (새 파일, I-Am 인코딩)
src/main/java/.../io/netty/packet/bacnet/BACnetWhois.java        (BACnetIAm 을 부르게)
src/main/java/.../io/netty/handler/BACnetHandler.java           (주기 전송)
src/main/java/.../io/netty/decoder/udp/BACnetDecoder.java       (I-Am 수신 무시, §6-4 면 범위 버그)
src/test/java/.../io/netty/packet/bacnet/BACnetIAmTest.java      (새 파일)
tools/testkit/scenarios/s27_bacnet_iam.py                        (새 파일)
```

`...` 은 `com/onionsoftware/mk119/commtestsuite` 다. 모두 `MK119CommunicationTestSuite/` 아래 경로다(testkit 제외).

---

## 9. 구현 기록 (2026-11-24)

| 항목 | 내용 |
|---|---|
| 브로드캐스트 되돌아옴 | macOS 에서 확인했다. 서브넷 브로드캐스트(예: 172.16.255.255:47808)로 보낸 패킷을 같은 PC 의 `0.0.0.0:47808` 소켓이 받는다. 그래서 §4 가 필요하다 |
| 장비 포트 | 처음 설계는 "BACnet 장비는 모두 47808 을 공유한다"를 전제로 했다. 이것은 편집기가 포트를 47808 로 고정해서 생긴 결과였다. `BACNET_DEVICE_ENDPOINT_DESIGN.md` 에서 고정을 없앴고, 이 문서의 머리말·§0·§3.4·§4 도 그에 맞게 고쳤다(2026-11-25). 장비마다 자기 포트에 뜨면 브로드캐스트가 47808 로만 가므로 자기 I-Am 을 받지 않는다 |
| 3바이트 Unsigned | Who-Is 범위 상한은 흔히 4194303(3바이트)으로 온다. `readUnsignedInteger` 가 3바이트를 읽지 못해 -1 이 되었으므로 §6-4 와 함께 고쳤다 |
| 주소 풀기 | `broadcast` 는 `channelActive` 에서 한 번만 푼다. 이름이면 DNS 를 타는데, 주기마다 이벤트 루프에서 기다리지 않게 하려는 것이다. 풀리지 않으면 경고를 남기고 주기 전송을 걸지 않는다. 설정을 저장하면 장비가 다시 떠서 다시 푼다 |
| I-Am 판별 | `BACnetIAm.isIAm` 이 `getByte` 로만 본다. 디코더 첫머리에서 쓴다 |
| testkit | `s27_bacnet_iam`. 장비 인스턴스는 기존 장비와 겹치지 않게 65000 을 쓴다. 저장하면 장비가 다시 떠서 대시보드 Last RX 가 비워지므로(None), "새로 찍히지 않음"은 None 또는 오래된 값으로 본다 |
