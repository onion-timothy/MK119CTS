# 에러 스키마 개편 — 공통 테이블 + 모드별 테이블

> 상태: **구현됨 (2026-11-30, 미커밋)**. §12 결정과 §15 구현 기록을 본다. STATUS 까지 구현했다(OPC UA 장비가 생기기 전까지는 고를 수 없다).
>
> 요청: 지금 `errors` 테이블 하나에 성격이 다른 에러 모드를 모두 넣어 모드마다 안 쓰는 칸이 NULL·0 으로 남는다.
> 공통 속성 테이블을 두고 모드마다 FK 로 이어진 테이블을 두어 그 모드의 값만 담는다. 클래스도 같은 모양으로 나눈다.
>
> 계기: OPC UA 2단계의 STATUS 모드(`docs/OPC_UA_SIMULATION_DESIGN.md` §7.4)가 값과 StatusCode 를 함께 담을 칸을 요구했다.

---

## 0. 요약

- `errors` 에는 모든 모드가 쓰는 것(장비, 모드, 빈도, 판정 주기, 켜짐)만 남긴다.
- 모드마다 테이블 하나를 둔다: `error_discard`, `error_timeout`, `error_garbage`, `error_disconnect`, `error_simulation`, (OPC UA 2단계) `error_status`.
  각 테이블의 PK 는 `errors.id` 를 가리키는 FK 이고, 그 모드가 쓰는 칸만 NOT NULL 로 갖는다.
- JPA 는 `@Inheritance(strategy = JOINED)` 로 매핑한다. 기존 `mode` 열을 그대로 판별 열(discriminator, 정수)로 쓴다. DB 코드 = enum 순서 규칙이 그대로 이어진다.
- 클래스: 추상 `Error` → 시스템 에러(DISCARD·TIMEOUT·GARBAGE·DISCONNECT)와 값 에러(SIMULATION·STATUS)로 갈라진다.
- 기존 데이터는 기동 마이그레이션(`BootMigrations`)이 모드 테이블로 옮기고, `errors` 의 옛 칸을 지운다.
- 개편하면서 지금 비어 있는 것을 채운다: 단건 등록·수정의 서버 검사(`ErrorValidator` ↔ JS), 없는 `/api/error/copyError`(목록 화면의 Deploy 버튼).

---

## 1. 현황 (코드로 확인한 사실)

### 1.1 테이블과 모드별 사용

`errors` 의 칸(엔터티 `db/bean/Error`)과 모드마다 쓰는 칸이다. ○ = 씀, · = 안 씀(0 또는 NULL 로 남음).

| 칸 | 타입(1.x DDL) | DISCARD | TIMEOUT | GARBAGE | DISCONNECT | SIMULATION |
|---|---|---|---|---|---|---|
| `device_id` | int NULL, FK devices | ○ | ○ | ○ | ○ | ○ |
| `mode` | int **NULL** | ○ | ○ | ○ | ○ | ○ |
| `frequency` | int NOT NULL | ○ | ○ | ○ | ○ | ○ |
| `interval` | int NULL | ○ | ○ | ○ | ○ | ○ |
| `enabled` | int NOT NULL | ○ | ○ | ○ | ○ | ○ |
| `error_duration` | int NULL | ○ | ○ | ○ | ○ | · |
| `timeout` | int **NOT NULL** | · | ○ | · | · | · |
| `garbage_length` | int **NOT NULL** | · | · | ○ | · | · |
| `simulation_id` | int NULL, FK simulations | · | · | · | · | ○ |
| `error_value` | double NULL | · | · | · | · | ○ |
| `simulation_stop` | int NULL | · | · | · | · | ○ |

한 행이 쓰는 모드 칸은 0~3개이고 나머지 2~5개는 뜻 없는 값이다. NOT NULL 인 `timeout`·`garbage_length` 는 다른 모드에서 0 으로 채워진다.

### 1.2 쓰는 곳

| 곳 | 하는 일 | 모드 칸 |
|---|---|---|
| `ErrorService` | CRUD, 에러마다 스케줄(`ErrorJobFactory`), 장비 기동 때 id 순 지터 슬롯 | — |
| `ErrorJobFactory` | SIMULATION → `SimulationErrorJob`, 나머지 → `ErrorJob` | `mode` |
| `ErrorJob` | 확률 판정 뒤 `IOServer.activateSystemError(error, duration)` | `error_duration`(0 이면 30) |
| `SimulationErrorJob` | 값을 `ERROR_SIMULATION` 으로 쓰고 `simulation_stop` 초 잠금. DB 장비는 SQL 로 | `simulation_id`·`error_value`·`simulation_stop` |
| `IOServer` | 장비당 활성 System Error 하나, 모드별 점유 통계(`ErrorStateStats`) | `mode` |
| `MkHandler.transmit` | 응답에 System Error 적용 | `timeout`·`garbage_length` |
| `DashboardController` | 활성 에러 표시 | `mode` |
| `ApiController` `/api/error/*` | errors·stats·addError·updateError·deleteError·setEnabled·batchValidate·batchInsert | 전부 |
| `WebController` | `/addError/{device}`, `/editError/{id}`, `/errors/batch` 뷰 | — |
| 화면 | `errors.html`(목록·통계·Deploy), `error_editor.html`, `batchAddErrors.html`, `dashboard.html` | 전부 |
| testkit | `cts.add_error`, s04·s05·s06·s10·s22 | 전부 |
| 시험 | `DbPortabilityIT`(1.x DB 에 errors 1행), `old-1x-*.sql` | 전부 |

### 1.3 개편 김에 고칠 것 (지금의 문제)

| 문제 | 근거 |
|---|---|
| 단건 등록·수정(`addError`·`updateError`)에 서버 검사가 없다. 검사는 일괄 등록에만 있다 | `ApiController.addError` 는 받은 엔터티를 그대로 저장한다. CLAUDE.md 의 "서버 검사기가 모든 쓰기 경로의 단일 입구" 규칙에 어긋난다 |
| 편집기와 일괄 검사의 규칙이 다르다 | 편집기는 duration 1~300, 일괄은 1 이상만 본다 |
| 목록 화면의 Deploy(다른 장비로 복사)가 없는 URL 을 부른다 | `errors.html` 이 `/api/error/copyError/{id}` 를 부르지만 Java 에 그 매핑이 없다 |
| 편집기가 mode 를 enum 순번(0~4)으로 보낸다 | Jackson 이 순번을 받아 줘서 동작하지만 순서에 기댄다 |
| `IOServer.errors` 는 채우기만 하고 읽는 곳이 없다 | `setErrors` 5곳, 읽기 0곳 |
| `mode` 가 NULL 일 수 있다 | 1.x DDL `mode int NULL` |
| 엔터티 이름 `Error` 가 `java.lang.Error` 를 가린다 | `ServerDataSnapshot` 주석처럼 헷갈리는 자리가 있다 |
| 시뮬레이션을 지울 때 그것을 대상으로 한 SIMULATION 에러를 정리하지 않는다 | `SimulationService.deleteSimulation` 은 에러를 보지 않는다. `errors.simulation_id` FK 때문에 삭제가 막히는지는 0단계에서 확인한다 |

---

## 2. 목표와 범위

- 모드마다 쓰는 값만 담는다. 모드 테이블의 칸은 NOT NULL 이 기본이다(뜻이 있는 빈 값만 NULL, 예: STATUS 의 값).
- 동작은 바꾸지 않는다. 스케줄·확률 판정·지터 슬롯·System Error 하나 규칙·통계·잠금 우선순위는 그대로다.
- 쓰기 경로마다 같은 검사를 지난다(화면·일괄·REST·복사).
- 범위 밖: 새 에러 모드 추가(STATUS 는 OPC UA 2단계), 에러 판정 방식 변경, 에러 이력 저장.

---

## 3. 스키마

```text
errors                         (공통)
  id              PK IDENTITY
  device_id       FK → devices.id        NOT NULL
  mode            int                    NOT NULL   판별 열. 값 = ErrorMode 순서(0 DISCARD … 4 SIMULATION, 5 STATUS)
  frequency       int                    NOT NULL   0~100 (%)
  interval        int                    NOT NULL   판정 주기(초)
  enabled         int                    NOT NULL   0/1

error_discard                  (DISCARD)
  error_id        PK, FK → errors.id
  duration_seconds int        NOT NULL   1~300

error_timeout                  (TIMEOUT)
  error_id        PK, FK → errors.id
  duration_seconds int        NOT NULL   1~300
  delay_seconds   int         NOT NULL   0~10      옛 timeout

error_garbage                  (GARBAGE)
  error_id        PK, FK → errors.id
  duration_seconds int        NOT NULL   1~300
  length          int         NOT NULL   1~1024    옛 garbage_length

error_disconnect               (DISCONNECT)
  error_id        PK, FK → errors.id
  duration_seconds int        NOT NULL   1~300

error_simulation               (SIMULATION)
  error_id        PK, FK → errors.id
  simulation_id   FK → simulations.id    NOT NULL
  value           double      NOT NULL             옛 error_value
  hold_seconds    int         NOT NULL   0~60      옛 simulation_stop. DB 장비는 0

error_status                   (STATUS, OPC UA 2단계에 만든다)
  error_id        PK, FK → errors.id
  simulation_id   FK → simulations.id    NOT NULL
  value           double      NULL                 비우면 지금 값을 그대로 잠근다(OPC UA 설계 §7.4)
  hold_seconds    int         NOT NULL   1~60
  status_code     bigint      NOT NULL             OPC UA StatusCode(UInt32)
```

- 칸 이름은 단위를 붙여 뜻이 드러나게 한다(`duration_seconds`, `delay_seconds`, `hold_seconds`). 옛 이름과의 대응은 §9 에 있다.
- `interval` 은 이름을 그대로 둔다. 예약어라 지금처럼 엔터티에서만 따옴표로 감싼다(`DbPortabilityGuardTest` 가 허용하는 꼴). 바꾸면 공통 테이블까지 옮겨야 해서 얻는 것에 비해 일이 크다(§12-7).
- 모드 테이블의 FK(`error_id` → `errors.id`)는 Hibernate 가 JOINED 매핑에서 만든다. 지우기는 JPA 가 자식 → 부모 순으로 하므로 CASCADE 를 걸지 않는다.
- STATUS 테이블은 이 개편에서 설계만 확정한다. 엔터티·잡·화면은 OPC UA 2단계에서 넣는다(§12-8).

---

## 4. 클래스

```text
Error                         abstract @Entity @Table("errors")
│                             @Inheritance(JOINED) @DiscriminatorColumn(name="mode", INTEGER)
│                             id, device, frequency, interval, enabled, abstract ErrorMode getMode(), shouldFire()
├─ SystemError                abstract, 중간층 — durationSeconds
│  ├─ DiscardError            @Entity @Table("error_discard")    @DiscriminatorValue("0")
│  ├─ TimeoutError            @Entity @Table("error_timeout")    @DiscriminatorValue("1")  + delaySeconds
│  ├─ GarbageError            @Entity @Table("error_garbage")    @DiscriminatorValue("2")  + length
│  └─ DisconnectError         @Entity @Table("error_disconnect") @DiscriminatorValue("3")
└─ ValueError                 abstract, 중간층 — simulation, value, holdSeconds
   ├─ SimulationError         @Entity @Table("error_simulation") @DiscriminatorValue("4")
   └─ StatusError             @Entity @Table("error_status")     @DiscriminatorValue("5")  + statusCode   (OPC UA 2단계)
```

- 하위 테이블의 PK 열 이름은 `@PrimaryKeyJoinColumn(name = "error_id")` 로 정한다.
- **판별 열은 기존 `mode` 를 쓴다.** 값이 지금의 `ErrorModeIntegerConverter`(enum 순번)와 같아 옛 행을 다시 쓰지 않아도 된다.
  Hibernate 는 JOINED 에서도 명시한 판별 열을 쓴다(`hibernate.discriminator.ignore_explicit_for_joined` 기본값 false). 0단계에서 두 DB 로 확인한다.
- `ErrorMode` enum 은 남긴다(대시보드·통계·JSON 이 쓴다). 각 하위 클래스가 `getMode()` 로 자기 값을 돌려준다. 순서 규칙(끝에만 붙인다)도 그대로다.
- **중간층 `SystemError`·`ValueError` 는 `@MappedSuperclass` 로 둔다.** 그러면 중간층 테이블이 생기지 않고 `duration_seconds` 등이 각 모드 테이블에 들어간다(§3 의 모양).
  엔터티 계층 가운데의 mapped superclass 는 JPA 가 허용한다. 0단계에서 Hibernate 5.6 이 두 DB 에 §3 대로 만드는지 본다.
  안 되면 필드를 모드 클래스마다 두고 `SystemError` 를 인터페이스로 바꾼다(§12-2).
- `StatusError` 의 `value` 만 NULL 을 받으므로 `@AttributeOverride` 로 그 열만 nullable 로 바꾼다.
- 이름: 기본 클래스를 `DeviceError` 로 바꾸는 것을 권한다(§12-1). 아래 글은 편의상 `Error` 로 쓴다.

---

## 5. 실행 코드

| 곳 | 바꿈 |
|---|---|
| `ErrorJobFactory` | `mode` 비교 대신 타입으로 고른다. `SystemError` → `SystemErrorJob`(옛 `ErrorJob`), `SimulationError` → `SimulationErrorJob`, (2단계) `StatusError` → `StatusErrorJob` |
| `ErrorJob` → `SystemErrorJob` | `SystemError` 를 받는다. duration 은 검사로 1 이상이 보장되므로 "0 이면 30" 을 뺀다(옛 0 은 마이그레이션이 30 으로 옮긴다) |
| `SimulationErrorJob` | `SimulationError` 를 받는다. 게이트의 `mode`·`errorValue == null`·`simulation == null` 검사가 타입과 NOT NULL 로 대체된다 |
| `IOServer` | `activeSystemError` 의 타입을 `SystemError` 로. `activateSystemError(SystemError)` 가 duration 을 스스로 꺼낸다. 쓰지 않는 `errors` 필드·`setErrors`·생성자 인자를 지운다 |
| `MkHandler.transmit` | `getTimeout()`·`getGarbageLength()` 대신 `TimeoutError.getDelaySeconds()`·`GarbageError.getLength()`. 모드 비교는 그대로 `getMode()` 로 해도 된다 |
| `DashboardController`, `ErrorStateStats` | `getMode()` 만 쓰므로 그대로 |
| `ErrorService` | 저장소는 `JpaRepository<Error, Integer>` 하나(다형 조회). `findErrorsByDeviceId` 는 모든 모드 테이블을 outer join 한다. 장비당 에러 수가 적어 문제없다 |
| `SimulationService.deleteSimulation` | 그 시뮬레이션을 대상으로 한 값 에러를 먼저 멈추고 지운다(§12-6) |
| OPC UA(`CtsApplicationContext`) | OPC UA 설계 §7.2 가 System Error 를 읽는 자리도 같은 타입을 쓴다 |

---

## 6. REST 와 JSON

### 6.1 자원

옛 동사형 `/api/error/*` 를 새 자원 `/api/errors` 로 옮긴다(`/api/testplans`·`/api/protocols` 와 같은 꼴, 새 `web/ErrorController`).

| 요청 | 하는 일 | 옛 URL |
|---|---|---|
| `GET /api/errors?device={id}` | 장비의 에러 목록 | `GET /api/error/errors/{device}` |
| `GET /api/errors/{id}` | 하나 | (없음 — 편집기는 목록에서 찾았다) |
| `POST /api/errors` | 만들기 | `PUT /api/error/addError` |
| `PUT /api/errors/{id}` | 고치기. mode 는 바꿀 수 없다 | `POST /api/error/updateError` |
| `DELETE /api/errors/{id}` | 지우기 | `DELETE /api/error/deleteError/{id}` |
| `PUT /api/errors/{id}/enabled` | 켜고 끄기 `{ "enabled": 1 }` | `/api/error/setEnabled/{id}/{enabled}` |
| `GET /api/errors/stats?device={id}` | 모드별 점유 통계 | `GET /api/error/stats/{device}` |
| `POST /api/errors/batch/validate` | 일괄 검사 | `POST /api/error/batchValidate` |
| `POST /api/errors/batch` | 일괄 등록 | `POST /api/error/batchInsert` |
| `POST /api/errors/copy` | 다른 장비로 복사 `{ "errorIds": [...], "targetDeviceIds": [...] }` | 화면만 있고 서버가 없던 `copyError` |

옛 URL 은 화면·testkit 을 같은 변경에서 옮기고 지운다(§12-3).

### 6.2 JSON

엔터티를 그대로 내보내지 않고 평평한 DTO(`ErrorView` / `ErrorForm`)를 쓴다. 지금은 `device` 객체 전체가 딸려 나간다.
mode 는 이름 문자열로만 받는다(순번 금지). 모드 칸은 그 모드일 때만 나타난다.

```json
{ "id": 7, "deviceId": 3, "mode": "TIMEOUT", "frequency": 100, "interval": 3, "enabled": 1,
  "durationSeconds": 8, "delaySeconds": 3 }

{ "id": 9, "deviceId": 3, "mode": "SIMULATION", "frequency": 20, "interval": 10, "enabled": 1,
  "simulationId": 12, "simulationName": "Boiler temp", "target": "3_100", "value": 999, "holdSeconds": 10 }
```

- `simulationName`·`target` 은 읽기 전용 표시 칸이다. 쓸 때는 `simulationId` 만 본다(일괄 등록은 이름으로 찾는다, 지금처럼).
- 그 모드에 없는 칸이 오면 무시하지 않고 검사가 막는다(`Field "delaySeconds" does not apply to DISCARD errors.`). 엉뚱한 칸이 조용히 버려지는 것을 막는다.

---

## 7. 검사

CLAUDE.md 의 다른 규칙처럼 Java 와 JS 에 같은 규칙을 둔다. 문구까지 같게 한다. **편집기 규칙이 기준이다.**

| Java | JS | 공용 사례 |
|---|---|---|
| `db/service/ErrorValidator` | `static/js/cts-error-rules.js`(편집기·일괄 등록이 같이 쓴다. 지금 두 화면에 따로 박힌 규칙을 옮긴다) | `src/test/resources/error-cases.json` — Java 는 `ErrorValidatorTest`, JS 는 `tools/check-error-rules.sh`(JXA) |

| 칸 | 규칙(편집기 기준) | 문구 |
|---|---|---|
| mode | 다섯 이름 중 하나. 고칠 때는 처음과 같아야 함 | `Invalid mode "{v}".` / `The mode of an error cannot be changed.` |
| frequency | 정수 0~100 | `Frequency must be 0 to 100.` |
| interval | 정수 1 이상 | `Interval must be 1 second or more.` |
| durationSeconds | 시스템 에러, 정수 1~300 | `Duration must be 1 to 300 seconds.` |
| delaySeconds | TIMEOUT, 정수 0~10 | `Delay must be 0 to 10 seconds.` |
| length | GARBAGE, 정수 1~1024 | `Length must be 1 to 1024 bytes.` |
| simulationId | SIMULATION, 그 장비의 시뮬레이션 | `Simulation {id} does not belong to this device.` |
| value | SIMULATION, 수 | `Error value must be a number.` |
| holdSeconds | SIMULATION, 정수 0~60. DB 장비는 0 만 | `Hold must be 0 to 60 seconds.` |
| 시스템 에러 + DB 장비 | DB 장비에는 서버가 없다 | `DB devices support SIMULATION errors only.` |
| 남는 칸 | §6.2 | `Field "{f}" does not apply to {mode} errors.` |

- 일괄 검사의 상한 없는 duration(지금 1 이상만)은 편집기의 1~300 에 맞춘다.
- 이 검사가 생기면 testkit s04 가 쓰는 `interval=0`("스케줄되지 않는 에러")은 막힌다. 그 시나리오는 `enabled=0` 으로 바꾼다.
- 정수 칸에 소수가 오면 막는다(지금 일괄 등록은 `intValue()` 로 잘라 버린다).

---

## 8. 화면

| 화면 | 바꿈 |
|---|---|
| `error_editor.html` | 칸은 그대로. 보내는 JSON 을 §6.2 로, mode 를 이름으로. 검사는 `cts-error-rules.js`. `/editError/{id}` 는 `GET /api/errors/{id}` 로 읽는다 |
| `errors.html` | 목록·통계·켜고 끄기·지우기 URL 을 §6.1 로. Deploy 가 `POST /api/errors/copy` 를 부른다(이제 동작한다) |
| `batchAddErrors.html` | 검사를 `cts-error-rules.js` 로. 엑셀 열 이름을 새 이름으로 하되 옛 이름도 받는다(아래) |
| `dashboard.html` | `mode` 만 쓰므로 그대로 |

엑셀 열(일괄 등록 템플릿):

| 새 열 | 같이 받는 옛 열 |
|---|---|
| `mode`, `frequency`, `interval`, `enabled` | 같음 |
| `durationSeconds` | `errorDuration` |
| `delaySeconds` | `timeout` |
| `length` | `garbageLength` |
| `simulationName` | 같음 |
| `value` | `errorValue` |
| `holdSeconds` | `simulation_stop` |

화면 글은 영어로 쓴다.

---

## 9. 기존 데이터 옮기기

`BootMigrations` 에 단계를 더한다. 장비가 뜨기 전에 돈다(`ServiceInitializer` 순서 1). `ddl-auto=update` 가 먼저 모드 테이블을 만들어 두므로 이 단계는 데이터를 옮기고 옛 칸을 지운다.

```text
단계 "Error mode tables"      (필요: errors.mode·error_duration·timeout·garbage_length·simulation_id·error_value·simulation_stop)
  옛 칸이 하나도 없으면 SKIP(이미 옮김)
  모드 테이블에 행이 없는 errors 행마다:
    DISCARD·DISCONNECT  → (id, duration = error_duration > 0 ? error_duration : 30)
    TIMEOUT             → + delay = timeout          (0~10 으로 자른다)
    GARBAGE             → + length = garbage_length  (1~1024 로 자른다)
    SIMULATION          → (id, simulation_id, value = error_value, hold = simulation_stop ?? 0)
    옮길 수 없는 행       → §12-5: mode NULL·범위 밖, SIMULATION 인데 simulation_id·error_value 가 NULL
  한 트랜잭션. 모드 테이블에 이미 있는 행은 건너뛰므로 다시 돌려도 같다

단계 "Legacy error columns"   (위 단계가 끝난 뒤)
  simulation_id 의 FK 를 지운다         ← 방언 SQL, 아래
  error_duration, timeout, garbage_length, simulation_id, error_value, simulation_stop 을 하나씩 DROP COLUMN
  없는 칸은 건너뛴다(멱등)
  mode·interval 의 NULL 을 막는다(NOT NULL 로) — NULL 행은 앞 단계에서 정리됐다
```

| 이름 대응 | |
|---|---|
| `error_duration` → `duration_seconds` | `timeout` → `delay_seconds` |
| `garbage_length` → `length` | `error_value` → `value` |
| `simulation_stop` → `hold_seconds` | `simulation_id` → `error_simulation.simulation_id` |

- **옛 칸을 꼭 지워야 하는 까닭:** `timeout`·`garbage_length` 가 NOT NULL 인데 새 엔터티는 이 칸을 모른다. 남겨 두면 새 에러를 만들 때 INSERT 가 실패한다.
- `ALTER TABLE errors DROP COLUMN x` 는 두 DB 가 같이 받는다. FK 지우기는 다르다(MariaDB `DROP FOREIGN KEY`, SQL Server `DROP CONSTRAINT`).
  FK 이름은 Hibernate 가 지은 것이라 `DatabaseMetaData.getImportedKeys` 로 찾는다. 이 방언 SQL 은 새 파일 `ErrorTableMigration.java` 에 모으고 `DbPortabilityGuardTest.DIALECT_FILES` 에 올린다.
  SQL Server 에서 칸에 기본값 제약이 걸려 있으면 그것도 먼저 지운다(1.x DDL 에는 없지만 손으로 만든 DB 를 생각해서).
- MariaDB 의 DDL 은 트랜잭션으로 되돌릴 수 없다. 그래서 DROP 을 칸마다 "있으면 지운다" 로 짜서 중간에 실패해도 다음 기동에 이어서 끝난다.
- 옮기기가 실패하면 다른 단계처럼 롤백하고 기동은 계속한다. 그때는 에러 화면·새 에러 등록이 실패하고, navbar 경고와 `GET /api/system/startup` 에 나온다.
- 옮긴 수와 정리한 행(id·까닭)을 기동 보고에 남긴다.

---

## 10. 시험

| 시험 | 사례 |
|---|---|
| `ErrorValidatorTest` + `error-cases.json` + `tools/check-error-rules.sh` | §7 표. Java 와 JS 가 같은 답 |
| `ErrorMappingTest`(단위, DB 없음) | 모드별 DTO ↔ 엔터티 변환, 남는 칸 거절, mode 는 이름만 받기. 실제 테이블 매핑은 두 DB 로 `DbPortabilityIT` 가 본다 |
| `DbPortabilityIT` | 1.x DB(옛 errors 1행)로 기동 → 모드 테이블에 옮겨졌는지, 옛 칸이 지워졌는지, 다시 기동해도 같은지. 두 DB 에서 FK 지우기. 새 스키마에서 다섯 모드를 하나씩 저장·조회·삭제 |
| testkit | `cts.add_error` 를 `/api/errors` 로. s04·s05·s06·s10·s22 가 그대로 통과. s04 의 `interval=0` 은 `enabled=0` 으로(§7). Deploy(copy) 시나리오를 하나 더한다 |
| 회귀 | `./gradlew build`·`dbTest`·testkit 전체. 기준은 3.0.0 의 315/315 |

---

## 11. 단계

| 단계 | 내용 | 끝났다고 보는 기준 |
|---|---|---|
| 0. 확인 | 최소 엔터티로 두 DB 에서: JOINED + 기존 `mode` 판별 열, 중간 `@MappedSuperclass`, 모드 테이블 FK 이름·모양. 지금 시뮬레이션 삭제가 SIMULATION 에러에 막히는지 | §3 모양이 두 DB 에 그대로 나온다. §12-2 결정 |
| 1. 엔터티·옮기기 | 엔터티 계층, 저장소, `BootMigrations` 두 단계, `ErrorTableMigration`, `DbPortabilityIT` | dbTest 통과(옛 DB → 새 스키마) |
| 2. 실행 | 잡·`IOServer`·`MkHandler`·`SimulationService.deleteSimulation` | build 통과, testkit s04·s05·s06·s10·s22 통과(옛 REST 를 잠깐 새 엔터티에 맞춰 둔 상태) |
| 3. 검사 | `ErrorValidator`, `cts-error-rules.js`, 공용 사례, JXA 도구 | 두 쪽이 같은 답 |
| 4. REST·화면 | `ErrorController`, DTO, 화면 3개, copy, 옛 `/api/error/*` 삭제, testkit 갱신 | 헤드리스 Chrome 으로 편집기·목록·일괄·Deploy 확인, testkit 전체 통과 |

단계마다 커밋한다. 접두어는 1·2 `refactor:`, 3 `feat:`(서버 검사 신설), 4 `feat:`(copy 신설 포함).

---

## 12. 정할 것 (2026-11-30 결정)

| # | 질문 | 결정 |
|---|---|---|
| 1 | 기본 클래스 이름 | `DeviceError`. 테이블 이름 `errors` 는 그대로 |
| 2 | 중간층 매핑 | `@MappedSuperclass`. 0단계(dbTest)에서 두 DB 에 §3 모양으로 만들어짐을 확인했다 |
| 3 | 옛 `/api/error/*` | 지웠다. 화면·testkit 은 `/api/errors` 로 옮겼다 |
| 4 | 일괄 등록 엑셀 열 이름 | **새 이름만 받는다.** 옛 이름 열이 있으면 `Unknown column "errorDuration".` 로 알린다(화면·서버 같은 문구) |
| 5 | 옮길 수 없는 옛 행 | ERROR 로그만 남기고 지운다(기동 보고 칸은 따로 두지 않음). 남겨 두면 다형 조회가 그 행에서 실패해 목록 전체를 막는다 |
| 6 | 시뮬레이션을 지울 때 그 값 에러 | 함께 멈추고 지운다. 삭제 확인 창에 `N error(s) on these simulations will also be deleted.` |
| 7 | `interval` 열 이름 | 그대로. 확률 판정 주기로 계속 쓴다 |
| 8 | STATUS | **이번에 구현.** SIMULATION + StatusCode(값을 쓰고 hold 동안 잠그며 같은 시간 품질을 건다, OPC UA 설계 §7.4). `ErrorValidator.supportsStatus`·`cts-error-rules.js` 의 `supportsStatus` 는 OPC UA 2단계(2026-11-30)에서 OPC_UA 로 열었다 |

---

## 13. 건드리는 파일

| 구분 | 파일 |
|---|---|
| 엔터티 | `db/bean/Error`(→ 계층 7개, 2단계 전에는 6개), `db/bean/Device`(`errors` 컬렉션 타입), `db/repository/ErrorRepository`, `db/bean/converter/ErrorModeIntegerConverter`(Error 에서 더는 안 씀 — 지울지 0단계에서 본다) |
| 옮기기 | `db/migration/BootMigrations`, 새 `ErrorTableMigration`, `DbPortabilityGuardTest`(`DIALECT_FILES`) |
| 실행 | `simulation/ErrorJob`(→ `SystemErrorJob`), `SimulationErrorJob`, `ErrorJobFactory`, `io/netty/IOServer`, `IOServerInstances`, `handler/MkHandler`, `db/service/ErrorService`, `SimulationService` |
| 검사 | 새 `db/service/ErrorValidator`, 새 `static/js/cts-error-rules.js`, 새 `src/test/resources/error-cases.json`, 새 `tools/check-error-rules.sh` |
| REST | 새 `web/ErrorController`, 새 DTO `web/bean/ErrorView`·`ErrorForm`, `web/ApiController`(옛 `/api/error/*` 삭제), `WebController`(`editError` 모델) |
| 화면 | `errors.html`, `error_editor.html`, `batchAddErrors.html` |
| 시험 | `DbPortabilityIT`, 새 `ErrorValidatorTest`, testkit `cts.py`·s04·s05·s06·s10·s22, 새 copy 시나리오 |
| 문서 | `CLAUDE.md`(Java↔JS 규칙 표에 `ErrorValidator` ↔ `cts-error-rules.js`, 웹 절의 REST 목록), `docs/OPC_UA_SIMULATION_DESIGN.md` §7.4 |

---

## 14. 이번 범위 밖

- 에러 판정 방식(장비당 System Error 하나, 먼저 틱한 에러 우선)과 지터 슬롯.
- 에러 발생 이력의 DB 저장.
- STATUS 의 엔터티·잡·화면(OPC UA 2단계).
- `errors` 의 `interval` 이름 바꾸기(§12-7).

---

## 15. 구현 기록 (2026-11-30)

- 엔터티: `db/bean/error/` — `DeviceError`(JOINED, 판별 열 `mode`), `SystemError`·`ValueError`(@MappedSuperclass),
  `DiscardError`·`TimeoutError`·`GarbageError`·`DisconnectError`·`SimulationError`·`StatusError`. 옛 `db/bean/Error`·`ErrorModeIntegerConverter` 삭제.
- `ErrorMode.STATUS`(5) 를 끝에 붙였다. `enums/OpcUaStatus` 가 고를 수 있는 StatusCode 표다(값은 Milo 1.1.8 `StatusCodes` 로 확인).
- 잡: `SystemErrorJob`(옛 `ErrorJob`), `ValueErrorJob`(옛 `SimulationErrorJob` + STATUS). `ServerData.applyStatus/statusCodeOf/isBlocked` 추가.
- `IOServer` 의 쓰지 않던 `errors` 필드·생성자 인자를 지웠다. `activateSystemError(SystemError)` 가 duration 을 스스로 읽는다.
- 옮기기: `BootMigrations` 의 "Error mode tables"·"Legacy error columns" 단계, 방언 파일 `ErrorTableMigration`(`DIALECT_FILES` 에 올림).
  `SchemaCheck` 가 JOINED 엔터티의 테이블마다 열을 보도록 고쳤다.
- REST `web/ErrorController`(`/api/errors`), DTO `ErrorForm`·`ErrorView`. 검사 `ErrorValidator` ↔ `static/js/cts-error-rules.js`, 공용 사례 `error-cases.json`(52건).
- 화면: 편집기·목록·일괄 등록·시뮬레이션 삭제 확인. 목록의 Deploy 는 `bootstrap is not defined` 로 모달이 열리지 않던 것을 `CtsModal.show` 로 고쳐 처음으로 동작한다.
- 확인: `./gradlew build` 234 통과, `dbTest` 두 DB 통과(옛 errors 7행 → 5행 옮김·2행 정리, 옛 칸 6개·FK 삭제, 두 번째 기동 0건),
  JS 사례 52/52, testkit 전체 통과(s29 에러 Deploy 추가), 헤드리스 Chrome 으로 편집기·목록·일괄 등록·Deploy·삭제 확인 창 확인.
- 로컬 `cts_std` 는 기동 때 옛 칸 6개가 지워졌다(에러 행 0건). 지우기 전 덤프는 `logs/error-schema/cts_std-before.sql`.
