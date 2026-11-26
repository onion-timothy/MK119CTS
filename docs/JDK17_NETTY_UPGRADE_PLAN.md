# JDK 17·Netty 업그레이드 — 작업 계획

> 상태: **저장소 작업 끝 (2026-11-26)**. 운영 서버 적용만 남았다(관리자, 절차는 `logs/upgrade/5-rehearsal/SUMMARY.md`).
>
> | 단계 | 결과 |
> |---|---|
> | 1 정리 | 8171a6b, 7077130 |
> | 2 Boot 2.7.18 | 0470d62(순환 참조 `@Lazy`), 67b1828 |
> | 3 Java 17 | be75da9 |
> | 4 Netty 4.1.141 | 5a1c450. paranoid 누수 검사에서 새 누수 없음(기존 `XGTHandler.generateBuffer` 누수는 그대로) |
> | 5 운영 전환 | af00fd2(3.0.0). 리허설은 운영 서버가 아니라 로컬 SQL Server 사본(1.x → 2.1.0 → 3.0.0)으로 했다. 스키마·데이터 변화 0 |
> | 6 OPC UA 문서 | `OPC_UA_SIMULATION_DESIGN.md` 를 Milo 1.1.8 기준으로 고쳤다 |
>
> §7 의 답: Boot 2.7.18, Netty 4.1.141, 버전 3.0.0, 운영 URL `encrypt=false`. 매 단계 build·dbTest·testkit(315/315)이 통과했다.
>
> 목적: 운영 런타임을 Java 8 에서 17 로 옮기고 Netty 를 올린다. OPC UA 시뮬레이션(`OPC_UA_SIMULATION_DESIGN.md`)이
> Java 17 전용인 Milo 1.x 를 쓸 수 있게 하는 선행 작업이다.

---

## 0. 요약

- 목표: **Java 17**, **Spring Boot 2.4.4 → 2.7.18**, **Netty 4.1.63 → 4.1.141.Final**. Gradle 7.6.4 는 그대로 둔다.
- Spring Boot 도 올려야 한다. 2.4.4 는 공식 지원이 Java 16 까지다. Java 17 지원은 2.5.5 부터다(§3.1).
- Netty 는 4.2 가 아니라 **4.1 최신**으로 간다. Milo 1.x 가 4.1 줄에 머물러 있고, Netty 는 4.1 과 4.2 가 한 classpath 에 공존할 수 없다고 밝혔다(§3.3).
- 코드가 막는 곳은 적다. 앱 클래스는 JDK 내부 API 를 쓰지 않는다(`jdeps` 0건). 고칠 것은 쓰지 않는 코드 두 곳뿐이다(§2.2).
- 위험은 코드 밖에 있다.
  - mssql-jdbc 10.2 의 `encrypt` 기본값이 true 로 바뀐다.
  - 운영 서버의 NSSM 서비스가 JDK 8 경로를 가리킨다.
  - 매뉴얼에 "Java 8 필수, 상위 버전으로 올리지 마십시오" 가 있다.
- 한 번에 한 가지만 바꾼다: 정리 → Boot 2.7.18(Java 8 그대로) → Java 17 → Netty → 운영 전환. 단계마다 같은 확인 세트(§5)를 돌린다.

---

## 1. 목표 버전

| 항목 | 지금 | 목표 | 까닭 |
|---|---|---|---|
| Java (toolchain·운영) | 8 | **17** | Milo 1.x 가 17 이상이다. LTS |
| Spring Boot | 2.4.4 | **2.7.18** | Java 8~21 지원. 2.x 의 마지막 판이라 `javax` 를 그대로 쓴다 |
| `io.spring.dependency-management` | 1.0.11.RELEASE | 1.0.15.RELEASE | Boot 2.7 과 짝. 2단계에서 Boot 문서로 확인한다 |
| Spring Framework | 5.3.5 | 5.3.31 | Boot BOM 이 정한다. Java 17 프록시 수정(5.3.9·5.3.11)이 들어 있다 |
| Hibernate | 5.4.29 | 5.6.15 | Boot BOM |
| Netty | `netty-all` 4.1.63 | **4.1.141.Final** (`netty-codec` 만 선언) | Milo 1.1.8 이 4.1.138, 1.2.0-RC3 가 4.1.140 이다. 같은 줄의 최신 |
| mssql-jdbc | 8.4.1.jre8 | 10.2.3.jre17 | Boot 2.7 BOM 은 10.2.3.jre8 이다. 17 에서는 jre17 변형을 쓴다 |
| mariadb-java-client | 2.1.2 (직접 고정) | 그대로 | 이번에는 바꾸지 않는다(§7-4) |
| Gradle | 7.6.4 | 그대로 | 이미 JDK 17 위에서 돈다(`gradle.properties`). Boot 2.7 플러그인이 7.x 를 지원한다 |
| Lombok | 1.18.28 | 그대로 | JDK 17 지원은 1.18.22 부터 |
| Gson | 2.9.1 | 그대로 | JDK 클래스를 리플렉션으로 직렬화하는 곳이 없다(§2.1) |
| Guava | 32.0.1-jre | 그대로 | Milo 1.x 는 Guava 를 자기 패키지로 옮겨 담아(shaded) 충돌하지 않는다 |

---

## 2. 현황 (코드로 확인한 사실)

### 2.1 JDK 17 에서 문제없는 것

| 확인 | 방법 | 결과 |
|---|---|---|
| 앱 클래스의 JDK 내부 API | JDK 17 `jdeps --jdk-internals` 를 2.1.0 bootJar 의 `BOOT-INF/classes` 에 | 0건 |
| Gson 이 JDK 클래스를 리플렉션하는가 | Gson 이 다루는 타입(`SimulationPolicy`, `Distribution`, 설정 Map) | String·enum·숫자·List 뿐이다 |
| `javax.xml.bind.DatatypeConverter` (패킷 로그 hex) | `jakarta.xml.bind-api-2.3.3.jar` 안 | `DatatypeConverterImpl` 이 API jar 에 있다. JDK 가 아니라 jar 에서 온다 |
| `javax.annotation.PreDestroy` | Boot starter | `jakarta.annotation-api` 1.3.5 가 이미 들어 있다 |
| Spring 순환 참조 | `@Lazy` 사용처 | `DeviceService`·`ErrorJobFactory` 가 `@Lazy` 로 끊어 두었다. 남은 순환은 2단계 기동으로 확인한다 |
| SQL 스크립트 초기화 | `src/main/resources/*.sql` | 없다. Boot 2.5 의 `spring.sql.init` 변경과 무관하다 |
| MVC 경로 패턴 | `@*Mapping` 의 `**` 중간 사용·정규식·접미사 | 없다. Boot 2.6 의 PathPatternParser 전환에 걸릴 패턴이 없다 |
| 날짜 형식의 Locale | `ofLocalized`·`SimpleDateFormat`·`Locale.KOREA` | 없다. JDK 9 의 CLDR 기본 전환과 무관하다 |
| 개발 환경 | `gradle.properties`, `.vscode/settings.json` | Gradle 과 VS Code 가 이미 Corretto 17.0.10 으로 돈다. toolchain 만 8 이다 |
| JDWP | `bootRun -PdebugPort=5005` | JDK 9+ 에서 포트만 주면 localhost 에만 바인드한다. VS Code 가 localhost 로 붙으므로 그대로 둔다 |

### 2.2 고칠 것

| 위치 | 문제 | 처리 |
|---|---|---|
| `io/netty/tool/ByteBufUtils` 368–373행 | Nashorn(`getEngineByName("js")`)을 초기화한다. Nashorn 은 JDK 15 에서 빠졌다 | 어디서도 쓰지 않는다. 지운다(17 에서는 `null` 이 될 뿐이라 막지는 않는다) |
| `io/netty/tool/udp/UdpChannel`, `UdpServerChannel` | Netty 내부(`AbstractChannel`, `ChannelOutboundBuffer`, `io.netty.util.internal.RecyclableArrayList`)와 epoll 을 직접 쓴다 | 패키지 밖에서 아무도 부르지 않는다(마지막 수정 2024-03 "전체 리팩토링"). Netty 를 올리면 가장 먼저 깨질 곳이라 지운다 |

### 2.3 의존 jar

JDK 17 `jdeps` 로 본 결과다.

| jar | 결과 | 판단 |
|---|---|---|
| `lib/ireasoningsnmp.jar` | JDK 패키지(`javax.crypto`, `javax.management`, `com.sun.jmx`) 클래스 253개를 jar 안에 같이 담았다. 그중 26개(`com.sun.jmx.*`)는 JDK 17 에 없다. `mx4j` SSL 어댑터가 JDK 에서 빠진 `com.sun.net.ssl.*` 를 쓴다 | Java 9+ 에서는 JDK 모듈의 패키지가 이기므로 jar 안의 복사본은 무시된다. CTS 가 쓰는 `com.ireasoning.protocol.snmp` 는 JDK 에도 있는 표준 `javax.management`·`javax.crypto` 클래스만 참조한다. 빠진 26개와 `com.sun.net.ssl` 은 mx4j·JMX 구현 쪽이다. **3단계에서 SNMP GET·SET 을 실제로 보내 확인한다** |
| `lib/etherip-1.0.0.jar` | 내부 API 없음 | Java 9+ 로 컴파일된 jar 라 오히려 17 이 맞다. `ServerDataSnapshot` 의 `CIPData.toString()` 우회는 그대로 둔다 |
| `netty-all-4.1.63` | `sun.misc.Unsafe`(jdk.unsupported), `sun.security.x509`(자체 서명 인증서 도구) | Unsafe 는 17 에서도 열려 있다. x509 는 CTS 가 쓰지 않는다 |
| `log4jdbc-log4j2-jdbc4.1-1.16` | 내부 API 없음 | 2013년 뒤로 갱신이 없다. URL 을 `jdbc:log4jdbc:` 로 줄 때만 쓴다(`DbKind`). 그대로 둔다 |
| `mariadb-java-client-2.1.2`, `gson-2.9.1`, `mssql-jdbc`, `hibernate-core`, `byte-buddy`, `javassist` | 내부 API 없음 | — |

### 2.4 운영과 문서

| 위치 | 지금 |
|---|---|
| `cts_manual_fresh.md` 2.1 | "JVM — **Java 8 필수**. 상위 버전으로 올리지 마십시오." |
| `cts_manual_fresh.md` NSSM 예시 | `nssm install MK119CTS "C:\Program Files\Java\jdk1.8.0_391\bin\java.exe" -jar ...` |
| `cts_manual_fresh.md` 5.1 | "`java -version` 으로 **1.8** 인지 확인." |
| `build.gradle` 주석 | "운영 런타임이 Java 8 이므로 toolchain 을 8 로 고정한다" |
| `CLAUDE.md` | "Java 8(toolchain 고정)" |
| `DbPortabilityIT` 537행 | "Java 8 이라 InputStream.readAllBytes 가 없다" |

운영 SQL Server(172.17.74.4, SQL Server 2025)는 TLS 1.2 를 지원하므로 JDK 17 이 TLS 1.0·1.1 을 꺼 둔 것과는 무관하다.
운영 `application.properties` 의 SQL Server URL 에 `encrypt` 가 있는지는 확인해야 한다(§4 5단계).

---

## 3. 외부 조사 요점

### 3.1 Spring Boot

- 2.4.4 문서는 "Java 16 까지 호환"이다. Java 17 은 2.5.5 부터다.
- Spring Framework 5.3.5 의 ASM 과 Byte Buddy 1.10.22 는 Java 17 클래스 파일을 읽는다. 하지만 Java 17 프록시 문제의 수정은 5.3.9(#27027)·5.3.11(#27490)에 들어갔다.
- 2.7.18(2023-11-23)이 2.x 의 마지막이다. Java 8~21 을 지원한다. OSS 지원은 끝났고 상용 지원만 2029년까지 있다.
- 2.4 → 2.7 사이에 이 앱에 걸릴 수 있는 변경은 다음과 같다.

| 판 | 변경 | 이 앱 |
|---|---|---|
| 2.5 | `jar` 태스크가 다시 켜져 `-plain.jar` 가 같이 나온다 | `tasks.named('jar') { enabled = false }` |
| 2.5 | `spring.datasource.*` 의 SQL 초기화 속성이 `spring.sql.init.*` 로 옮겨 가고, `data.sql` 이 Hibernate 보다 먼저 돈다 | `.sql` 이 없다. 운영 properties 에 옛 속성이 있는지만 본다 |
| 2.6 | 순환 참조 금지가 기본 | 기동으로 확인. 걸리면 그 자리에 `@Lazy`(지금 쓰는 방식). `spring.main.allow-circular-references=true` 는 쓰지 않는다 |
| 2.6 | Spring MVC 경로 매칭이 PathPatternParser 로 | 걸릴 패턴 없음(§2.1). testkit 의 화면·REST 시나리오로 확인 |
| 2.6·2.7 | 2.4·2.5 에서 deprecated 된 속성 삭제 | `spring-boot-properties-migrator` 를 잠깐 넣어 개발·운영 properties 를 본다 |
| 2.7 | mssql-jdbc 10.2: `encrypt` 기본값 true | §3.2 |

### 3.2 mssql-jdbc

- 10.2.0 부터 `encrypt` 기본값이 true 다. 서버 인증서를 믿을 수 없으면 접속이 실패한다.
- 되돌리는 방법은 둘이다.
  - `encrypt=false`: 지금(8.4.1)과 같은 동작이다.
  - `trustServerCertificate=true`: 암호화는 하되 인증서를 검증하지 않는다.
- `encrypt=false` 라도 로그인 패킷은 TLS 로 보낸다. 이것은 지금도 같다.
- `DbPortabilityIT` 의 기본 URL 은 이미 `encrypt=false` 다. 운영 URL 만 확인하면 된다.

### 3.3 Netty 와 Milo

| 사실 | 출처 |
|---|---|
| 최신: 4.1.141.Final, 4.2.21.Final (둘 다 2026-11-16) | github.com/netty/netty/releases |
| **4.1 은 2027-07-01 에 EOL**. 그때까지 버그·보안 수정만 한다 | netty.io/news/2026/09/09/4-1-EOL-announcement.html |
| 4.2 이전 안내서: "4.1 과 4.2 는 classpath 에 공존할 수 없다". `NioEventLoopGroup` 은 deprecated, 기본 allocator 는 adaptive 로 바뀐다 | Netty 4.2 Migration Guide |
| `netty-all` 은 4.1.69 부터 클래스가 없는 묶음 jar 다(모듈 38개에 의존) | netty.io/news/2021/10/11/4-1-69-Final.html |
| Milo 1.1.8 = Netty 4.1.138, 1.2.0-RC3 = 4.1.140. Milo 는 의존성 갱신에서 `[4.2.0,)` 를 무시하고, 4.2 전환 PR(#1646)은 병합되지 않았다 | Maven Central POM, eclipse-milo PR #1793·#2190 |
| Boot 2.7.18 BOM 의 Netty 는 4.1.101. `ext['netty.version']` 로 올린다(BOM 이 `netty-bom:${netty.version}` 을 들여온다) | Boot 2.7.18 BOM, Gradle 플러그인 문서 |

그래서 이번에는 4.1.141 로 간다. 4.2 이전은 Milo 가 4.2 로 옮기거나 4.1 EOL 이 다가올 때 따로 한다(§8).

---

## 4. 단계

단계마다 커밋 하나다. 단계가 끝날 때마다 앱을 다시 띄운다(`tools/app.sh restart`). toolchain·의존성이 바뀌어 핫스왑으로는 반영되지 않는다.

### 0단계 — 기준선 (main, 바꾸지 않음)

지금 상태에서 §5 의 확인 세트를 모두 돌려 결과를 남긴다. 이후 단계는 이것과 비교한다.

- `./gradlew build` 결과와 시험 수
- `./gradlew dbTest` 보고서 `build/db-it/report-{mariadb,sqlserver}.md` → 보관용 사본
- `python3 -u tools/testkit/run.py --report=<기준선>.md`(약 8분 30초). 실패한 시나리오는 단독으로 다시 돌려 재현되는지 본다
- 기동 로그의 WARN·ERROR 줄, 기동 시간, bootJar 크기(지금 77 MB), 장비를 다 띄운 뒤 힙 사용량

### 1단계 — 정리 (Java 8, Boot 2.4.4 그대로)

- `ByteBufUtils` 의 Nashorn 초기화와 `javax.script` import 를 지운다.
- `io/netty/tool/udp/` 를 지운다.
- (선택) Lombok 을 `implementation` 에서 `compileOnly` 로 옮긴다. 지금은 런타임 jar 에 Lombok 이 들어간다.
- 확인: `./gradlew build`, testkit 전체.
- 커밋: `refactor: 쓰지 않는 Nashorn 초기화와 UDP 채널 코드를 지운다`

### 2단계 — Spring Boot 2.7.18 (Java 8 그대로)

Boot 2.7 은 Java 8 을 지원한다. JDK 를 바꾸기 전에 Boot 만 올려, 문제가 생기면 Boot 탓인지 JDK 탓인지 가를 수 있게 한다.

```groovy
plugins {
    id 'org.springframework.boot' version '2.7.18'
    id 'io.spring.dependency-management' version '1.0.15.RELEASE'
    id 'java'
}
// Boot 2.5 부터 jar 태스크가 -plain.jar 를 따로 만든다. 배포물은 bootJar 하나다
tasks.named('jar') { enabled = false }
```

- `netty-all` 4.1.63·`mariadb-java-client` 2.1.2·Gson·Guava·Lombok 은 직접 적은 버전이 BOM 보다 앞선다. 이 단계에서 바뀌지 않는다.
- mssql-jdbc 가 8.4.1 → 10.2.3.jre8 로 바뀐다. `encrypt` 기본값이 바뀌므로 SQL Server URL 을 모두 확인한다(§3.2).
- `spring-boot-properties-migrator` 를 `runtimeOnly` 로 잠깐 넣고 기동해 개발 properties 의 경고를 본 뒤 뺀다.
- 기동이 순환 참조로 실패하면 그 고리에 `@Lazy` 를 단다(주석에 고리를 적는다, `DeviceService` 처럼).
- `CtsSqlServerDialect` 의 부모 `SQLServer2012Dialect` 는 Hibernate 5.6 에도 있다. 컴파일과 dbTest 로 확인한다.
- 확인: §5 전부. 특히 dbTest 보고서를 기준선과 비교한다(Hibernate 5.6 의 `ddl-auto=update` 가 새로 만드는 DDL 이 없어야 한다).
- 커밋: `build: Spring Boot 2.7.18 로 올린다`

### 3단계 — Java 17

```groovy
// 운영 런타임을 Java 17 로 옮겼다. Milo 1.x(OPC UA)가 17 이상이다 — docs/JDK17_NETTY_UPGRADE_PLAN.md
java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(17)
    }
}
ext['mssql-jdbc.version'] = '10.2.3.jre17'
```

- `build.gradle` 의 Java 8 주석 두 곳(toolchain, JDWP)을 고친다. JDWP 인자는 그대로 둔다(§2.1).
- `DbPortabilityIT` 의 `readAllBytes` 우회는 그대로 두거나 `InputStream.readAllBytes()` 로 바꾼다(선택).
- 확인: §5 전부와 아래.
  - SNMP: testkit s21(GET) + `snmpset`(macOS 기본 net-snmp)으로 SET 한 번. ireasoning jar 확인용이다(§2.3).
  - EtherNet/IP: s24, s19(스냅샷).
  - 로그에서 `InaccessibleObjectException`, `NoClassDefFoundError`, `NoSuchMethodError`, `IllegalAccessError` 를 찾는다. JDK 17 은 불법 리플렉션을 경고 없이 막는다.
  - 힙: JDK 17 의 기본 GC 는 G1 이다(8 은 Parallel). 기준선과 같은 장비 수에서 힙 사용량을 비교한다.
- 커밋: `build: Java 17 로 올린다`

### 4단계 — Netty 4.1.141

```groovy
ext['netty.version'] = '4.1.141.Final'
// netty-all 은 4.1.69 부터 모듈 38개를 묶은 빈 jar 다. 쓰는 모듈만 적는다.
// ByteToMessageDecoder·MessageToMessageDecoder 가 codec 에 있고, buffer·transport·common 이 따라온다
implementation 'io.netty:netty-codec'
```

- 1단계에서 epoll·unix 를 쓰던 코드가 빠졌으므로 `netty-codec` 하나로 import 가 모두 풀려야 한다. 안 풀리면 그 모듈만 더한다.
- API 는 4.1 안에서 호환된다. 컴파일 deprecation 경고는 목록으로 남기고 이번에는 고치지 않는다.
- 확인: §5 전부와 아래.
  - 누수: `-Dio.netty.leakDetection.level=paranoid` 로 띄워 testkit 전체를 돈 뒤 로그에서 `LEAK:` 을 찾는다.
    `tools/app.sh` 가 `bootRun` 에 JVM 인자를 넘기는 길이 없으므로 `build.gradle` 의 `bootRun` 에 `-PnettyLeak` 속성을 더한다.
  - 프로토콜별 실제 통신: s10(System Error 4종 — DISCONNECT 의 언바인드·리바인드), s24(EtherNet/IP TCP), s25(XGT), s26·s27(BACnet UDP), s21(SNMP UDP), s15(GENERIC·RCU).
- 커밋: `build: Netty 4.1.141 로 올린다`

### 5단계 — 운영 전환

- 매뉴얼(`cts_manual_fresh.md`)을 고친다. 존댓말과 매뉴얼 문체를 따른다.
  - 2.1: "JVM — **Java 17** 이 필요합니다."
  - NSSM·systemd 예시의 java 경로를 JDK 17 로
  - 5.1: "`java -version` 으로 **17** 인지 확인합니다."
  - PDF·DOCX 산출물을 다시 만든다.
- `CLAUDE.md` 의 스택 줄을 고친다(Java 17, Spring Boot 2.7).
- 버전을 올린다(§7-6). 커밋 `build: <버전>`.
- 운영 서버(172.17.74.4):
  1. JDK 17 을 설치한다. JDK 8 은 되돌리기용으로 남긴다.
  2. 운영 `application.properties` 의 SQL Server URL 에 `encrypt=false` 를 넣는다(§7-3). 옛 `spring.datasource.initialization-mode` 같은 속성이 있으면 지운다.
  3. **복제본 cts2 로 먼저 띄운다.** `GET /api/system/startup` 에 문제 0, 변경 0 인지 본다. 2.1.0 때와 같은 절차다.
     스키마는 기동 전후에 `INFORMATION_SCHEMA.COLUMNS` 를 떠서 비교한다.
  4. `nssm set MK119CTS Application "<JDK 17>\bin\java.exe"` 로 서비스 경로를 바꾸고 새 jar 로 띄운다.
- 되돌리기는 §6.

### 6단계 — OPC UA 설계 문서 개정

`OPC_UA_SIMULATION_DESIGN.md` 를 Milo 1.1.8(그때 1.2.0 이 나왔으면 1.2.0) 기준으로 고친다.

- 0.6.16 의 CVE·동결 문제, Netty·Guava 충돌을 다룬 절(설계 문서 §2.3·§2.4)이 빠진다.
- System Error 는 1.x 의 공식 훅(`OpcServerTransportConfig` 의 파이프라인 커스터마이저)으로 다시 설계한다(설계 문서 §7.2).
- **새 위험**: Milo 1.1.8 은 slf4j 2.0.20 으로 빌드되었고, Boot 2.7 은 slf4j 1.7.36 + logback 1.2 로 고정한다.
  Milo 가 slf4j 2.0 전용 API 를 부르는지 OPC UA 0단계에서 확인한다. slf4j 2.x 를 쓰면 logback 1.2 바인딩이 무시된다.

---

## 5. 확인 세트

| 확인 | 명령 | 통과 기준 |
|---|---|---|
| 단위 시험 | `./gradlew build` | 실패 0. 시험 수가 기준선과 같다 |
| DB 이식성 | `./gradlew dbTest` (Docker MariaDB 3306·SQL Server 1433) | 두 보고서가 기준선과 같다 |
| 통합 시나리오 | `python3 -u tools/testkit/run.py --report=<단계>.md` | 기준선에서 통과한 시나리오가 모두 통과. 실패는 단독 재실행으로 재현을 먼저 본다 |
| 기동 | 앱 로그·`GET /api/system/startup` | 새 ERROR·WARN 줄 없음, StartupReport 문제 0 |
| 산출물 | bootJar 크기·기동 시간 | 기준선과 비교해 기록(통과 기준은 아니다) |

---

## 6. 되돌리기

- 단계마다 커밋 하나라 `git revert` 로 단계 단위로 되돌린다.
- 운영은 JDK 8 과 2.1.0 jar 를 지우지 않는다. NSSM 의 Application 경로와 jar 를 되돌리면 된다.
- DB: 5단계 3번에서 cts2 의 스키마 변경 0 을 확인하므로 2.1.0 이 같은 DB 로 다시 뜬다.
  변경이 나오면 운영 전환을 멈추고 그 DDL 을 먼저 본다.

---

## 7. 정할 것

| # | 질문 | 권장 |
|---|---|---|
| 1 | Spring Boot 목표 | **2.7.18**. Boot 3.x 는 `javax` → `jakarta`, Hibernate 6(`CtsSqlServerDialect`·`DialectSelector` 재작성)이 따라와 이번 범위를 넘는다. 2.7 은 OSS 지원이 끝났다는 점은 받아들인다 |
| 2 | Netty 목표 | **4.1.141**. 4.2.21 은 Milo 1.x 와 공존할 수 없다. 4.1 EOL(2027-07-01) 전에 다시 본다 |
| 3 | 운영 SQL Server URL | **`encrypt=false`** — 지금(8.4.1)과 같은 동작. 암호화가 필요하면 `trustServerCertificate=true` |
| 4 | MariaDB 드라이버 2.1.2(2017) | 이번엔 그대로. dbTest 가 17 에서 실패하면 같은 2.x 의 최신 2.7.15 로 |
| 5 | Gradle 7.6.4 | 그대로. 8.x 는 따로 |
| 6 | 버전 번호 | **3.0.0** — 운영 설치 요구사항(JVM)이 바뀐다. 기능 변화가 없다는 쪽을 보면 2.2.0 |
| 7 | 운영 전환 시점과 JDK 17 설치 | 사용자·서버 관리자가 정한다. 5단계 3번(cts2 리허설)까지는 운영에 영향이 없다 |

---

## 8. 이번 범위 밖

- Spring Boot 3.x (jakarta, Hibernate 6). 2.7 의 OSS 지원 종료를 생각하면 따로 계획한다.
- Netty 4.2 이전. Milo 가 4.2 로 옮기거나 4.1 EOL(2027-07-01)이 다가오면 한다.
  `NioEventLoopGroup` → `MultiThreadIoEventLoopGroup(NioIoHandler.newFactory())`, allocator 기본값 변경 확인이 주된 일이다.
- Gradle 8.x, MariaDB 드라이버 3.x, Gson 2.14(java.time 어댑터), log4jdbc 제거.
- Java 17 문법(record, switch 식 등)으로 코드를 바꾸는 일.

---

## 9. 건드리는 파일

| 단계 | 파일 |
|---|---|
| 1 | `io/netty/tool/ByteBufUtils.java`, `io/netty/tool/udp/UdpChannel.java`·`UdpServerChannel.java`(삭제), `build.gradle`(Lombok, 선택) |
| 2 | `build.gradle`, 순환 참조가 나오면 그 클래스, `application.properties`(옛 속성이 있으면) |
| 3 | `build.gradle`, `DbPortabilityIT.java`(선택) |
| 4 | `build.gradle` |
| 5 | `cts_manual_fresh.md` 와 산출물, `CLAUDE.md`, `build.gradle`(version), 운영 서버의 `application.properties`·NSSM 설정 |
| 6 | `docs/OPC_UA_SIMULATION_DESIGN.md` |
