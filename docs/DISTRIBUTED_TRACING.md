# IT:DA — OpenTelemetry · Grafana Tempo 기반 분산 추적

> Gateway → 업무 서비스(HTTP·Feign) → Kafka → Outbox로 이어지는 예약 Saga와 장비 장애 처리 흐름을 **하나의 Trace ID로 따라갈 수 있도록** 분산 추적 환경을 구축하고 검증한 기록입니다.
>
> **기준:** 2026-12-16 로컬 Docker Compose 환경(Apple Silicon, arm64)에서 실행 검증. 관련 이슈 [#304](https://github.com/HEALO-WORLD/ITDA/issues/304).
> 이 문서는 **로컬에서 실제 실행해 확인한 결과**와 **코드·공식 소스 분석으로 판단한 내용**을 구분해 적었습니다. 운영(EC2) 환경 검증은 아직 하지 않았습니다.

## 목차

1. [도입 배경과 목표](#1-도입-배경과-목표)
2. [아키텍처](#2-아키텍처)
3. [Brave에서 OpenTelemetry로 전환](#3-brave에서-opentelemetry로-전환)
4. [Trace Context 전파 흐름](#4-trace-context-전파-흐름)
5. [DLT Consumer 계측 개선](#5-dlt-consumer-계측-개선)
6. [민감 정보 보호](#6-민감-정보-보호)
7. [불필요한 Trace 수집 개선](#7-불필요한-trace-수집-개선)
8. [검증 결과](#8-검증-결과)
9. [Grafana Tempo와 TraceQL 사용 방법](#9-grafana-tempo와-traceql-사용-방법)
10. [실행 환경별 설정](#10-실행-환경별-설정)
11. [검증하지 못한 항목과 후속 개선](#11-검증하지-못한-항목과-후속-개선)
12. [참고 자료](#12-참고-자료)

---

## 1. 도입 배경과 목표

IT:DA의 검사 예약은 HTTP 요청 접수 → Feign 동기 검증 → Outbox 저장 → Kafka 명령·결과 교환(HOLD → 확정)으로 이어지는 **비동기 Saga**입니다. 장비 장애가 등록되면 slot → institution·referral로 이벤트가 퍼지고, 후속 처리는 스케줄러가 이어받습니다.

Prometheus·Grafana로 서비스별 메트릭은 볼 수 있었지만 다음 질문에는 답하기 어려웠습니다.

- 한 의뢰 요청이 어떤 서비스·토픽을 거쳐 `CONFIRMED`가 되었는가?
- 지연이 Feign 검증, Outbox 발행 대기, Kafka 소비 중 어디에서 생겼는가?
- Kafka 소비 실패 메시지가 어떤 요청에서 시작되었는가?

| 목표 | 결과 |
|---|---|
| HTTP·Feign·Kafka·Outbox를 하나의 Trace로 연결 | ✅ 실행 검증 (§8.2) |
| 관측 시스템 장애가 업무에 영향을 주지 않음 | ✅ Collector 중단 상태에서 예약 확정 확인 (§8.3) |
| Trace에 환자·인증 정보가 남지 않음 | ✅ 앱 1차 + Collector 2차 방어선 (§6) |
| 기존 Prometheus 메트릭·경보 유지 | ✅ (§7.3, §8.3) |

## 2. 아키텍처

```mermaid
flowchart LR
    subgraph Apps["Spring Boot 서비스 (Micrometer Observation → OTel SDK)"]
        GW[gateway-service]
        INS[institution-service]
        SLOT[slot-service]
        REF[referral-service]
        EU["eureka-server<br/>(Trace 전송 끔)"]
    end
    K[(Kafka)]
    GW -- HTTP + traceparent --> REF & SLOT & INS
    REF -- Feign + traceparent --> INS & SLOT
    REF -- Outbox → Kafka 헤더 traceparent --> K --> SLOT
    SLOT -- Outbox → Kafka --> K --> REF & INS

    Apps -- "OTLP/HTTP :4318<br/>(SpanExportingPredicate로 인프라 span 제외)" --> COL
    subgraph COL["OpenTelemetry Collector 0.166.0"]
        direction LR
        R[otlp receiver] --> ML[memory_limiter] --> TR["transform/redact-url<br/>(URL 쿼리 제거)"] --> TX["transform/redact-exception<br/>(예외 메시지·스택 제거)"] --> B[batch] --> E[otlp_http]
    end
    E --> TEMPO[("Grafana Tempo 3.1.1<br/>보관 72h")]
    TEMPO --> GF[Grafana 13.2.4<br/>Tempo 데이터소스]
    PROM[Prometheus] -- "/actuator/prometheus (기존 유지)" --> Apps
```

| 구성 요소 | 역할 | 설정 파일 |
|---|---|---|
| Micrometer Observation + Tracing(OTel bridge) | HTTP 서버·클라이언트, Feign, Kafka, `@Scheduled` 계측. 하나의 Observation이 **메트릭과 span을 함께** 만든다 | 각 서비스 `build.gradle`, `application.yml` |
| OpenTelemetry Collector | 수신 → 메모리 보호 → 민감 URL 정리 → 예외 메시지·스택트레이스 정리 → 배치 → Tempo 전송 | `docker/otel/otel-collector.yml` |
| Grafana Tempo | Trace 저장·조회(TraceQL). 블록 보관 72시간 | `docker/tempo/tempo.yml` |
| Grafana | Tempo 데이터소스(uid `tempo`) | `docker/grafana/provisioning/datasources/datasource.yml` |

Collector·Tempo는 업무 서비스의 `depends_on`에 넣지 않았습니다. 관측 시스템이 내려가도 업무 서비스의 기동과 요청 처리는 막히지 않습니다(§8.3에서 실행 확인).

## 3. Brave에서 OpenTelemetry로 전환

**전환 전(확인된 사실):** 각 서비스는 `micrometer-tracing-bridge-brave`만 사용했고 **span을 외부로 보내는 Reporter가 없었습니다.** Trace ID는 로그에만 찍히고 span은 어디에도 저장되지 않았습니다.

**전환 이유:**

| 관점 | 내용 |
|---|---|
| 저장소 | 팀이 Collector + Tempo 인프라를 먼저 구축했고(커밋 `d5cd41d`), Tempo는 OTLP를 기본 수신 방식으로 쓴다 |
| 표준 | OTLP는 벤더 중립 표준이다. Brave에서 Tempo로 보내려면 Zipkin 형식 Reporter를 따로 둬야 한다 |
| 처리 단계 | Collector를 거치면 앱 수정 없이 속성 정리(§6.3)·필터·샘플링을 추가할 수 있다 |
| Spring Boot 4 | `spring-boot-starter-opentelemetry`가 OTel SDK·OTLP Exporter·Micrometer bridge를 한 번에 구성한다 |

**변경 내용:** 5개 서비스 `build.gradle`에서 Brave를 제거하고 `spring-boot-starter-opentelemetry`를 추가했습니다. slot·referral은 Feign 계측용 `feign-micrometer`를 추가했습니다. 런타임 classpath에 Brave가 남지 않은 것을 5개 서비스 모두에서 확인했습니다. 업무 코드와 API는 바꾸지 않았고, Brave API를 쓰던 Outbox 테스트 4개를 OTel SDK 기반으로 옮겼습니다.

## 4. Trace Context 전파 흐름

W3C `traceparent` 헤더(`00-<traceId 32자리>-<부모 spanId 16자리>-<flags>`)로 전파합니다.

| 구간 | 방식 | 근거 |
|---|---|---|
| Client → Gateway → 서비스 | Gateway가 SERVER span을 만들고, 하위 서비스로 보낼 때 CLIENT span(`HTTP GET`)과 `traceparent`를 추가 | Spring Cloud Gateway `ObservedRequestHttpHeadersFilter` |
| 서비스 → 서비스(Feign) | `feign-micrometer`가 CLIENT span을 만들고 헤더를 추가 | `spring.cloud.openfeign.micrometer.enabled`(기본 true) |
| Kafka 발행·소비 | `spring.kafka.template/listener.observation-enabled: true`로 PRODUCER·CONSUMER span 생성, 헤더로 전파 | 기본값은 false라 각 서비스에서 켬 |
| **Outbox** | 이벤트 저장 시 `OutboxTraceListener`(`@PrePersist`)가 현재 context를 `trace_parent` 컬럼에 기록 → `OutboxPublisher`가 발행할 때 이를 부모로 `outbox publish` span을 열고 Kafka로 전파 | DB 트랜잭션과 Kafka 발행 사이의 시간 차가 있어도 같은 Trace로 이어진다 |
| `@Scheduled` 작업 | 실행마다 새 루트 span(`task <bean>.<method>`) | Boot `ScheduledTasksObservationAutoConfiguration` |

**Outbox 부모 결정 보완(이번 PR):** `trace_parent`가 없거나 형식이 잘못된 경우, `Propagator.extract()`는 **현재 context(= 스케줄러 실행 span)**를 부모로 삼습니다(`OtelPropagator#extract` → W3C 추출 실패 시 `Context.current()` 유지). 스케줄러 span은 §7에서 Tempo 전송을 제외하므로, 그대로 두면 발행 span이 부모 없는 조각이 됩니다. 그래서 부모를 정하는 동안만 `tracer.withSpan(null)`로 현재 span을 비워서 다음과 같이 동작하게 했습니다.

- 유효한 `trace_parent`: 저장된 원래 Trace를 잇는다(기존과 같음).
- 없거나 잘못된 경우: **새 Trace의 루트**가 된다. Kafka 헤더도 새 Trace로 전파된다.
- 샘플링되지 않은 `trace_parent`(flags `00`): span을 기록하지 않고 같은 Trace Context만 다음 서비스로 전파한다(Parent-based 샘플링 유지).

수정 전 코드에서는 위 경우를 검증하는 테스트 중 2건이 실패하고, 수정 후에는 통과하는 것을 확인했습니다.

### 4.1 Feign 네트워크 오류 CLIENT span 보완 (Feign 13.6.1 → 13.13)

**문제:** 연결 거부·연결 타임아웃·응답 타임아웃·연결 리셋처럼 Feign 호출이 `IOException`으로 끝나면 Feign CLIENT span이 Tempo에 없고 `http.client.requests` 지표도 남지 않았습니다. 응답 타임아웃은 상대 서비스가 `traceparent`를 이미 받은 뒤라, 상대의 SERVER span이 **존재하지 않는 부모**를 가리키는 조각이 됐습니다.

**원인:** feign-micrometer 13.6.1의 `MicrometerObservationCapability`는 `client.execute()`를 `catch (FeignException ex)`로만 감쌌습니다. `IOException`은 이 catch를 지나쳐 `Observation.error()`·`stop()`이 불리지 않았고, `SynchronousMethodHandler`가 Observation 밖에서 `RetryableException`(status -1)으로 바꿉니다. HTTP 4xx·5xx는 `execute()`가 응답을 정상 반환한 뒤 디코더에서 `FeignException`이 되므로 영향이 없었습니다.

**수정:** OpenFeign 공식 수정([PR #3407](https://github.com/OpenFeign/feign/pull/3407), 13.13에 처음 포함)을 씁니다. 모든 예외에서 `error()`를 부르고 `finally`에서 `stop()`하며, 호출 동안 `Observation.Scope`를 엽니다. slot·referral의 `build.gradle` `dependencyManagement`에서 **Feign 모듈 5개만** 13.13으로 고정했습니다(`feign-core`·`feign-micrometer`·`feign-slf4j`·`feign-form`·`feign-form-spring`). Spring Boot·Spring Cloud 버전과 다른 서비스는 바꾸지 않았습니다.

| 검토한 방법 | 판단 |
|---|---|
| Spring Cloud 업그레이드 | 2025.1.x(spring-cloud-openfeign 5.0.x)는 최신 2025.1.5까지 13.6.1을 관리한다. 13.13 이상을 관리하는 2026.0(openfeign 5.1, Feign 13.17)은 Spring Boot 4.2 기반이라 범위 밖 |
| `feign.version` BOM 속성 덮어쓰기 | 쓰지 않음. feign-bom 13.13의 부모 POM이 jackson-bom 2.22.0·junit-bom 6.1.0 등을 import해 **Jackson 2(2.21.7→2.22.0)·JUnit(6.0.3→6.1.0)·gson·error_prone까지 바뀌었다**([OpenFeign #3505](https://github.com/OpenFeign/feign/issues/3505)와 같은 현상) |
| **Feign 모듈 개별 고정(채택)** | 공식 수정을 그대로 받고, Feign 외 버전은 바뀌지 않는다 |
| Capability 하위 클래스로 직접 보완 | 동작은 같았으나 라이브러리 내부 로직을 복사해 유지해야 한다 |
| AOP·별도 계측 | 기존 Capability와 span·지표가 중복될 위험 |

**호환성 확인**

- 의존성 비교(compile·runtime·testCompile·testRuntime classpath, 두 서비스): 바뀐 것은 Feign 5개(13.6.1→13.13)와 `feign-form-spring`의 직접 의존성 `commons-text`(1.13.0→1.15.0, 프로젝트 코드에서 쓰지 않음)뿐이다. 앱 이미지의 jar도 같은 결과(Jackson 2는 2.21.7 유지).
- 바이너리 호환: spring-cloud-openfeign-core 5.0.4가 참조하는 Feign 클래스·메서드 118개를 13.13 jar에 대조. 찾지 못한 7개(상속 메서드, 선택 의존성인 hc5·http2 클라이언트)는 13.6.1에서도 똑같이 찾지 못하는 항목이라 새로 깨지는 참조는 없다.
- 보안: 13.14~13.19 릴리스 노트에 보안 공지 없음(13.16의 CodeQL ReDoS·XSS 수정은 이 프로젝트가 쓰지 않는 모듈 대상). OSV 조회에서 13.13 모듈 5개와 commons-text 1.15.0 취약점 없음(2026-12-17 기준).
- **위험:** Spring Cloud가 검증한 조합이 아니다. 13.6.1~13.13 사이 Feign 변경이 Spring Cloud OpenFeign 5.0.4와 충돌할 가능성은 회귀 테스트·전체 테스트·로컬 E2E로만 확인했다.

**제거 조건:** Spring Cloud BOM이 Feign 13.13 이상을 관리하게 되면 두 `build.gradle`의 `dependencySet` 블록을 지우고, `FeignErrorTracing*Test`가 그대로 통과하는지 확인한다.

**수정 전후(네트워크 오류 한 번)**

| 항목 | 13.6.1 | 13.13 |
|---|---|---|
| Feign CLIENT span | 없음 | 1개, `ERROR`, `exception.type`(예: `java.net.SocketTimeoutException`), `http.status_code=CLIENT_ERROR` |
| 상대가 받은 `traceparent` | 내보내지지 않은 span을 가리킴(응답 타임아웃 시 상대 span이 부모 없는 조각) | 실제 CLIENT span을 가리킴 |
| `http.client.requests` | 기록 안 됨 | `error=<예외 클래스>`, `http_status_code=CLIENT_ERROR` 시계열로 1건 |
| 호출 중 로그 MDC | 부모 span | Feign CLIENT span(예: LoadBalancer 경고 로그가 CLIENT span ID를 가짐) |
| 업무 예외·응답 | `RetryableException`(status -1) → 각 서비스의 기존 변환 | 같음 |

- 새 지표 시계열(`error≠none`)이 생긴다. 저장소의 대시보드·경보는 `http_client_requests`를 쓰지 않는다.
- 예외 메시지·상태 설명은 Collector `transform/redact-exception`(§6.5)으로 `redacted`가 되고, `exception.type`만 남는다.

**검증**

- 회귀 테스트(로컬 전용 테스트 서버만 사용): referral `FeignErrorTracingIntegrationTest` 7개는 앱 전체 컨텍스트의 실제 `InstitutionClient`·LoadBalancer·타임아웃 설정으로 200·400·404·500·503 응답, 연결 거부, 응답 타임아웃, 연결 리셋, LoadBalancer 인스턴스 없음, 오류 다음 정상 요청을 확인한다. 시도당 CLIENT span 1개, 부모·Trace ID, 상대가 받은 `traceparent`, 호출 중 Observation scope, 호출 후 MDC·Observation 복원, 지표 1건(중복 없음)·태그, 예외 타입, readTimeout 2초를 본다. slot `FeignErrorTracingTest` 2개는 실제 Feign 설정으로 정상 호출과 연결 거부(업무 예외 `REFERENCE_SERVICE_UNAVAILABLE` 유지)를 본다.
- 13.6.1로 되돌린 격리 사본에서 같은 테스트를 돌리면 referral 7개 모두, slot은 연결 거부 1개가 실패한다(네트워크 오류는 CLIENT span 0개, HTTP 응답·LoadBalancer 503은 호출 중 scope 없음). 13.13에서는 모두 통과한다.
- 전체 테스트: slot 351개(건너뜀 1), referral 1,214개, 실패 0. Kafka 재시도·DLT 추적과 예외 정보 보호 테스트를 포함한다.
- 연결 타임아웃(라우팅되지 않는 주소)은 환경마다 결과가 달라 자동 테스트에서 빼고 따로 실행했다: connectTimeout 1초에 끊기고 CLIENT span `ERROR`·`SocketTimeoutException`, 지표 1건.
- 로컬 E2E(격리 Compose 프로젝트, 가상 데이터, referral → institution 호출):

| 시나리오 | 응답 | Trace |
|---|---|---|
| 정상 예약 Saga | 201 → `CONFIRMED` | span 21개, 4개 서비스, 루트 1개, 부모 없는 span 0개(기존 구조와 같음) |
| institution 일시 정지(응답 타임아웃) | 503 `INSTITUTION_SERVICE_UNAVAILABLE`, 2.08초 | CLIENT span `ERROR`·`SocketTimeoutException`(2,016ms). 재개 뒤 institution이 처리한 SERVER span이 이 CLIENT span의 자식으로 연결 |
| institution 중지 직후(남은 인스턴스 정보로 접속) | 같은 503, 약 1.04초 | CLIENT span `ERROR`·`SocketTimeoutException`(connect timeout, 1,006ms), 자식 없음 |
| 인스턴스 정보 갱신 뒤(LoadBalancer 인스턴스 없음) | 같은 503, 약 30ms | CLIENT span `UNSET`·`http.status_code=503`, 예외 이벤트 없음 |
| institution 재시작 뒤 | 201 | span 21개, 4개 서비스 |

  Prometheus `http_client_requests_seconds_count`: `SocketTimeoutException`/`CLIENT_ERROR` 5건, `503` 9건으로 보낸 요청 수와 같다. Tempo 원본 JSON에서 가상 마커·예외 메시지·스택트레이스·쿼리스트링 0건(`redacted`만 남음).

**한계(바꾸지 않은 동작)**

- HTTP 4xx·5xx 응답의 CLIENT span 상태는 `UNSET`이다(`http.status_code`로 구분). 13.13에서도 같다.
- 디코더 단계의 `IOException`(응답 본문을 읽다 실패)은 span이 응답 코드로 끝난 뒤 생겨 오류로 기록되지 않는다.
- LoadBalancer 인스턴스 없음은 예외가 아니라 503 응답이라 `UNSET`·503이다. 실제 503과는 상대 SERVER span이 없고 LoadBalancer 경고 로그가 있다는 점으로 구분한다.
- 응답 전에 연결이 끊기면 JDK `HttpURLConnection`이 요청을 내부에서 한 번 더 보낸다(GET·POST 모두, Feign 버전과 무관한 기존 동작). CLIENT span은 Feign 시도 단위라 1개이고, 상대는 요청을 2번 받을 수 있다.
- 운영(EC2) 환경은 검증하지 않았다.

## 5. DLT Consumer 계측 개선

**문제:** DLT 전용 리스너 팩토리(`deadLetterListenerContainerFactory`)는 Boot 기본 팩토리가 아니라 직접 만든 팩토리라 `observation-enabled`가 적용되지 않았습니다. 실패 메시지가 DLT로 이동하는 데까지만 Trace에 보였고, **DLT 소비와 저장 구간은 보이지 않았습니다.**

**개선:** slot·referral의 DLT 팩토리에 두 가지만 명시적으로 적용했습니다.

```java
factory.getContainerProperties().setObservationEnabled(kafkaProperties.getListener().isObservationEnabled());
factory.setRecordInterceptor(mdcRecordInterceptor);   // 로그 MDC에 eventId·eventType
```

Boot의 `ConcurrentKafkaListenerContainerFactoryConfigurer`로 설정을 통째로 적용하지 않은 이유는, `ack-mode`·`auto-startup` 등 DLT 팩토리의 기존 동작(기본 ack mode BATCH, 10초 간격 무한 재시도 오류 처리)까지 바뀌기 때문입니다.

**결과(실행 검증):** `slot-results process(ERROR) → slot-results-dlt send → slot-results-dlt process`가 하나의 Trace로 이어지고, DLT 저장 테이블(`p_dead_letter_events`)에도 저장됩니다. slot의 `slot-commands-dlt`도 같은 결과입니다.

### 5.1 DLT 재처리와 최초 실패 Trace 연결 (Span Link)

**문제:** 관리자가 실패 메시지를 재처리(`POST /api/v1/{slot|referral}-dead-letters/{id}/reprocess`)하면 새 관리자 요청 Trace에서 원본 토픽으로 다시 발행됩니다. DLT 저장 행에는 Trace 정보가 없어서, **재처리 Trace에서 최초 실패 Trace를 찾을 방법이 없었습니다**(DB 행의 eventId로 로그를 거꾸로 찾아야 했음).

**왜 부모가 아니라 Span Link인가**

| 방식 | 문제 |
|---|---|
| 저장한 traceparent를 재처리의 **부모**로 사용 | 관리자 요청(Gateway → 서비스) Trace가 끊긴다. 최초 실패가 며칠 전이면 몇 일짜리 Trace 하나가 되고, Tempo 보관 기간(72h)이 지나 원본이 지워지면 부모 없는 조각이 남는다 |
| 재발행 메시지에 원래 traceparent를 그대로 실음 | 위와 같음. 또 재처리로 생긴 재소비·재-DLT가 최초 Trace에 섞여 구분이 어렵다 |
| **관리자 요청을 부모로 두고 최초 실패를 Link** (채택) | 재처리 Trace는 관리자 요청부터 재소비까지 온전하고, 최초 실패 Trace는 Link로 이동 가능. 원본이 보관 기간을 넘겨 지워져도 재처리 Trace는 그대로 남는다 |

**Trace 구조**

```text
[변경 전]
Trace A (최초 실패): slot-commands process(ERROR) → slot-commands-dlt send → slot-commands-dlt process(DB 저장)
Trace B (관리자 재처리): http post .../reprocess → slot-commands send → slot-commands process      ← A와 연결 정보 없음

[변경 후]
Trace A: (같음) ……………………… slot-commands-dlt send(span S) ─┐  DB: trace_parent = 00-A-S-01
Trace B: http post .../reprocess (SERVER)                      │
         └ dead-letter reprocess (INTERNAL, link → A/S) ◀──────┘
             └ slot-commands send → slot-commands process (재소비. 다시 실패하면 → slot-commands-dlt send(span S2) → 새 DLT 행 trace_parent = 00-B-S2-..)
Trace C: 두 번째 재처리 → dead-letter reprocess (link → B/S2)   ← 재-DLT가 반복되면 Link가 사슬로 이어진다
```

**구현 요점(slot·referral 동일)**

- **저장:** `DeadLetterConsumer`가 DLT 레코드의 `traceparent` 헤더를 `p_dead_letter_events.trace_parent`에 그대로 저장합니다. spring-kafka가 DLT 발행 때 이 헤더를 지우고 새로 넣으므로(`KafkaRecordSenderContext`) 값은 **DLT send span**을 가리킵니다. 헤더가 없거나 2개 이상이거나 형식이 틀리면(version `00`만, 소문자 hex, 전부 0인 ID 거부) NULL로 저장하고 DLT 저장은 그대로 진행합니다(`DeadLetterTraceParent`). baggage·tracestate는 저장하지 않습니다.
- **재처리:** 행 잠금·PENDING 확인 뒤 재발행 구간만 `dead-letter reprocess` span으로 감쌉니다(`DeadLetterReprocessTracing`). Micrometer 공개 API(`Span.Builder.addLink`)로 **시작 전에** Link를 붙이고, 부모는 현재 span(관리자 요청)으로 명시합니다. 저장한 값은 부모로도, 전파기 fallback으로도 쓰지 않습니다. 재발행 메시지의 `traceparent`는 Kafka Observation이 재처리 span 기준으로 새로 넣습니다.
- **sampled:** flags 전체가 아니라 sampled 비트(최하위 비트)로 판단합니다(`01`·`03` → true, `00`·`02` → false). sampled=false인 문맥도 Link로 남깁니다(OTel SDK는 유효한 ID면 sampled 여부와 무관하게 Link를 유지). 다만 그 원본 Trace는 수집되지 않았으므로 Link를 따라가도 열리지 않습니다.
- **속성:** `dead_letter.original_topic`만 남기고, 값이 각 서비스의 DLT 원본 토픽 목록(slot: `slot-commands`, referral: `slot-results`·`equipment-events`)에 있을 때만 붙입니다. deadLetterId·eventId·관리자 ID는 span 속성·메트릭 태그로 쓰지 않습니다. 새 메트릭은 없습니다.
- **실패 처리:** span 생성·Link 변환이 실패해도 span 없이 기존대로 재발행합니다(관측 실패가 재처리를 막지 않음). 재발행 실패(타임아웃·인터럽트 포함)면 span을 ERROR로 끝내고 기존 예외(`DEAD_LETTER_REPUBLISH_FAILED`, 503)를 그대로 던집니다. Tracer 빈이 없거나 tracing이 꺼진 환경에서는 기존과 같이 동작합니다.
- **바꾸지 않은 것:** ADMIN 검사, 비관적 잠금, PENDING 검사, 15초 발행 타임아웃, 트랜잭션, 재시도·BackOff·ACK, 멱등성, DLT 중복 방지, 예외 매핑, 응답 DTO(`DeadLetterDetailResponse`).

**의미와 한계**

- `REPROCESSED`는 **Kafka 재발행 성공**을 뜻합니다. 원래 Consumer의 업무 처리 성공은 뜻하지 않습니다. 재소비 결과는 재처리 Trace의 `... process` span 상태(또는 새 DLT 행)로 확인합니다.
- 재처리 span은 재발행이 끝나면 닫히고, DB 커밋(`REPROCESSED` 기록)은 그 뒤입니다. 재발행 성공 후 커밋이 실패하면 메시지는 이미 발행됐는데 행은 `PENDING`으로 남을 수 있습니다(변경 전부터 있던 동작. 재소비는 Consumer 멱등성으로 처리). 이때 Trace에는 재처리 span이 정상(UNSET)으로 보입니다.
- 거부된 요청(403·404·409)은 재처리 span을 만들지 않습니다(관리자 요청 SERVER span만 남음).
- Tempo 보관 기간은 72시간입니다. 최초 실패가 그보다 오래됐으면 Link는 남지만 원본 Trace는 열리지 않습니다. 기존 행(NULL)과 형식이 틀린 값은 Link 없이 재처리됩니다.
- 재발행 실패 시 관리자 요청 SERVER span은 503 응답이어도 UNSET입니다(예외를 `@ExceptionHandler`가 처리하는 기존 동작). 실패는 하위 `dead-letter reprocess` span의 ERROR로 확인합니다.

**DB 변경과 적용 방법**

```sql
-- slot_db, referral_db 각각. 파일: */src/main/resources/db/manual/dead_letter_trace_parent.sql
ALTER TABLE p_dead_letter_events ADD COLUMN IF NOT EXISTS trace_parent varchar(55);   -- nullable, 기본값·인덱스 없음
```

- 모든 환경이 `ddl-auto: update`라 새 버전 앱이 기동하며 같은 컬럼을 추가합니다. 그래도 **배포 전에 운영자가 수동 SQL을 먼저 적용**합니다: ADD COLUMN은 메타데이터만 바꾸지만 ACCESS EXCLUSIVE 락을 잠깐 잡으므로, 앱 기동 중 긴 트랜잭션 뒤에서 대기하며 다른 쿼리를 막는 상황을 피하려는 것입니다.
- 스크립트는 `SET LOCAL lock_timeout = '3s'`로 대기를 제한합니다. 시간 초과(SQLSTATE `55P03`)면 아무것도 바뀌지 않으니 잠시 후 다시 실행합니다. `IF NOT EXISTS`라 반복 실행해도 안전합니다.
- 적용 순서: ① slot_db·referral_db에 수동 SQL 적용 → ② 결과 확인 쿼리(파일 끝)로 `character varying(55)`, `is_nullable = YES`, 기본값 없음 확인 → ③ 앱 배포.
- 기존 행은 NULL로 남습니다(backfill 없음).
- **롤백 호환:** 이전 버전 앱은 이 컬럼을 모르고 INSERT 컬럼 목록에서도 빼므로, 컬럼이 있는 DB에서 그대로 동작합니다. 롤백 때는 앱만 되돌리고 **컬럼은 지우지 않습니다**(Flyway 등 스키마 관리 도구는 도입하지 않음).
- 검증: `DeadLetterTraceParentSchemaTest`(기존 행이 있는 이전 버전 테이블에 2회 적용, 이전 버전 INSERT 성공, 인덱스 수 불변, 다른 트랜잭션이 행을 잠근 상태에서 약 3초 뒤 `55P03`로 실패하고 변경 없음, 엔티티 매핑과 컬럼 정의 일치).

**검증 결과**

자동화 테스트(Testcontainers Kafka·PostgreSQL, 서비스별):

| 테스트 | slot | referral | 확인 내용 |
|---|---|---|---|
| `DeadLetterTraceParentTest` | 27 | 27 | 유효·누락·중복 헤더, 형식·길이·0 ID, flags 00·01·02·03·80·ff·fe의 sampled 판단 |
| `DeadLetterReprocessTracingTest` | 20 | 20 | 부모 = 현재 span, Link = 저장 문맥, 발행 실패·타임아웃·인터럽트(플래그 유지), 403·404·409 span 없음, Tracer 없음·NOOP, span 생성 실패 시 재발행 1회, Context 복원 |
| `DeadLetterReprocessTracingIntegrationTest` | 6 | 3 | 실제 HTTP 재처리: DB 값 = DLT send span, 재처리 span 부모 = 관리자 SERVER span, 재발행·재소비 전파, 재-DLT 사슬, NULL·잘못된 값 행, (slot) 발행 실패 503·PENDING, 403·404·409 |
| `DeadLetterTraceParentSchemaTest` | 3 | 3 | 위 DB 변경 검증 |

- 변이 확인: 저장 제거(Consumer에서 `null` 저장), Link 제거, scope 제거(`withSpan` 없음)를 각각 넣으면 두 서비스 모두 새 테스트가 실패한다.
- 재소비 **성공** 경로(slot `HELD`, referral 예약 `HELD`)는 통합 테스트로 확인했다. 로컬 E2E에서는 재현하지 않았다: slot은 검증 실패(키 불일치·필드 누락·JSON 오류)만 DLT로 보내므로 같은 메시지를 다시 보내면 다시 실패하며, 업무 로직을 바꾸지 않는 범위에서는 성공 조건을 만들 수 없다.

로컬 E2E(2026-12-21, 격리 Compose 프로젝트, 가상 데이터, Gateway 경유 실제 관리자 API):

| 시나리오 | 결과 |
|---|---|
| 신규 DLT 저장 | DB `trace_parent` = Tempo의 `<topic>-dlt send` span (slot·referral 모두 일치) |
| 관리자 재처리 Trace | `gateway http post` → `HTTP POST` → `http post /api/v1/{slot\|referral}-dead-letters/{deadLetterId}/reprocess` → `dead-letter reprocess`(Link) → `<topic> send` → `<topic> process` → (재실패 시) `<topic>-dlt send` → `<topic>-dlt process`. 루트는 Gateway, 관리자 Trace ID가 끝까지 유지됨 |
| Span Link | Tempo 원본 JSON의 `links`에 원본 traceId·DLT send spanId. 재처리 span 속성은 `dead_letter.original_topic` 하나 |
| TraceQL | `{ link:traceID = "<원본>" }`, `{ link:spanID = "<DLT send span>" }` 각각 재처리 Trace 1건. `{ name = "dead-letter reprocess" && link:traceID != nil }` = Link 있는 재처리만 |
| 재-DLT 사슬 | 재처리 1 → 재실패 → 새 DLT 행 `trace_parent` = 재처리 1 Trace의 DLT send span → 재처리 2의 Link = 재처리 1 Trace (slot·referral) |
| 기존 NULL 행 | Link 없이 정상 재처리, 재발행·재소비 전파 정상 |
| 원본이 Tempo에 없는 경우 | 72시간이 지나 삭제된 원본, sampled=false로 수집되지 않은 원본(flags `00`) 모두 저장값으로 Link가 만들어짐. Link 대상 Trace만 열리지 않음 |
| REQUESTER·토큰 없음 | Gateway에서 403·401, 행은 PENDING 유지 |
| 정상 예약 Saga | `CONFIRMED`, span 21개, 4개 서비스, 루트 1개 |
| 민감 정보 | 수집한 Trace JSON 14건에서 환자 표식·예외 메시지·payload·Authorization·관리자 ID·`traceparent` 문자열 0건, 쿼리스트링 점검 TraceQL 0건 |
| DB 적용·롤백 | 이전 버전 앱 실행 중 수동 SQL 2회 적용(2회차 skip) → 신규 앱 기동(추가 ALTER 없음) → 이전 이미지로 되돌림: 새 DLT 저장(`trace_parent` NULL)과 `trace_parent`가 있는 행의 재처리 모두 정상, 컬럼 유지 |

참고(관찰): Tempo `/api/v2/traces/{id}`는 없는 Trace에도 HTTP 200과 빈 `{"trace":{}}`를 돌려준다. 원본 존재 여부는 상태 코드가 아니라 span 수로 판단한다. Tempo 원본 JSON의 Link에는 trace flags(sampled)가 나오지 않는다.

## 6. 민감 정보 보호

### 6.1 발견한 문제

Gateway를 거친 `GET /api/v1/referrals?patientName=...` 요청에서 **Gateway CLIENT span의 `http.uri`에 쿼리스트링 전체가 기록**되어, URL 인코딩된 환자명이 Tempo에 저장되었습니다.

- **원인:** Spring Cloud Gateway 5.0.4 `DefaultGatewayObservationConvention#getHighCardinalityKeyValues`가 `request.getURI().toString()`을 그대로 기록한다.
- 다른 URL 속성 점검 결과(Tempo 저장 데이터 전수 조회):

| 속성 | 실제 값 | 판정 |
|---|---|---|
| Gateway CLIENT `http.uri` | 전체 URL + 쿼리 | ❌ 문제 지점 |
| 서비스 SERVER `http.url` | path만 기록(Spring `DefaultServerRequestObservationConvention`) | 안전 |
| Feign CLIENT `http.url` | `?role={role}` 같은 **템플릿**만 기록 | 안전 |
| `url.full`, `url.query`, `http.target` | 생성되지 않음 | 해당 없음 |

### 6.2 1차 방어선 — 애플리케이션(Gateway)

`QueryStrippingGatewayObservationConvention`을 `GatewayObservationConvention` 빈으로 등록했습니다. Gateway 자동 구성이 `ObjectProvider<GatewayObservationConvention>`으로 이 빈을 받아 쓰는 공식 확장 지점입니다.

- 특정 파라미터만 가리지 않고 **쿼리스트링 전체**를 제외한다. 앞으로 검색 조건이 추가되어도 따로 등록할 필요가 없다. userinfo와 fragment도 제외하고 scheme·host·port·path만 남긴다.
- 기록되는 값만 바뀐다. **실제로 하위 서비스로 전달되는 URL과 쿼리는 그대로다**(통합 테스트에서 하위 서비스가 받은 쿼리가 원문과 같은지 검증).
- span이 만들어지는 JVM 안에서 제거하므로 **Collector로 전송되기 전에** 사라진다.
- low-cardinality 키(route id, method, status)는 바꾸지 않으므로 Prometheus 메트릭은 그대로다.

| 대안 | 판단 |
|---|---|
| `ObservationFilter` | 모든 Observation에 전역으로 적용되고, 키 이름을 맞혀 값을 바꾸는 방식. 값을 만드는 지점을 고치는 Convention이 더 정확하다 |
| Collector에서만 제거 | 민감 정보가 한 번은 네트워크로 전송된다. 그래서 2차 방어선으로만 사용한다 |

### 6.3 2차 방어선 — Collector `transform/redact-url`

Collector 0.166.0 core 배포판에 `transform` processor(traces: Beta)가 포함된 것을 `components` 명령으로 확인하고 적용했습니다. 배포판은 바꾸지 않았습니다.

| 대상 | 처리 |
|---|---|
| `http.uri`, `http.url`, `url.full` | userinfo 제거(`scheme://user:pw@host` → `scheme://host`) 후 첫 `?` 또는 `#` 이후 제거 |
| `http.target`, `uri` | 첫 `?` 또는 `#` 이후 제거 |
| `url.query`, `url.fragment` | 키 삭제 |

- 모든 구문에 `where IsString(...)` 조건을 둬서 속성이 없거나 문자열이 아니면 건너뛴다. 없는 키에 대한 `delete_key`는 오류가 아니다.
- **오류 처리 정책은 `error_mode: propagate`(기본값)를 명시**했다. 구문 실행 오류가 나면 해당 데이터 묶음을 Tempo로 보내지 않는다(fail-closed). `ignore`는 가리지 못한 원본을 그대로 보낼 수 있어(fail-open) 의료 데이터 특성상 택하지 않았다. 정상 상황에서는 문자열 정규식과 타입 조건만 쓰므로 실행 오류가 나지 않는다.
- 민감 정보가 배치·재시도 큐에 머무르지 않도록 파이프라인 순서를 `memory_limiter → transform/redact-url → batch`로 두었다.
- 문법 검증: `otelcol validate`로 통과 확인. 함수 이름을 일부러 틀리게 바꾸면 OTTL 파싱 오류가 나는 것도 확인해서, 이 명령이 OTTL 문법까지 검사한다는 것을 검증했다.

**가상 OTLP Trace 직접 전송 결과:** userinfo·인코딩된 환자명·연락처·가상 주민번호 형식·fragment를 넣은 span을 Collector로 직접 보냈다. Tempo 원문에서 `patientName`, `010-0000`, `가상환자`, `%EA`, 비밀번호 문자열, `?`, `#`이 모두 0건이었다. 업무 ID 속성, 상태 코드, 부모·자식 관계는 유지되었고, 숫자형 `http.url`은 오류 없이 원래 값으로 통과했다.

**한계(2차 방어선이 막지 못하는 것):**

- 위 키 이외의 속성, span 이름, resource 속성 안의 민감 정보 (예외 메시지·스택트레이스는 §6.5의 `transform/redact-exception`이 따로 처리한다)
- 경로(path) 자체에 들어간 개인정보(현재 API는 ID만 path에 사용)
- Collector를 거치지 않고 다른 경로로 전송되는 데이터, 로그(로그는 별도 점검 필요)
- Feign 템플릿 URL의 쿼리 **이름**(`?role={role}`)도 함께 제거된다(값이 아니므로 정보 손실이 작아 규칙 단순화를 택함)

### 6.4 수정 전 데이터 처리

수정 전에 생성된 **테스트 Trace(가상 환자명 포함)는 삭제하지 않았습니다.** Tempo 보관 정책(72시간)에 따라 만료됩니다. 수정 시점 이후 데이터만 TraceQL로 따로 조회해 검증했습니다(§9.2 예시).

### 6.5 Kafka 예외 정보와 DLT 헤더

**발견한 문제(Kafka 재시도 추적 검증 중, 가상 마커로 재현):** 소비 실패 span에 예외 메시지가 그대로 기록되었다.

- Micrometer `OtelSpan.error()`는 `exception` 이벤트에 `exception.type`·`exception.message`·`exception.stacktrace`(cause 체인 메시지 포함)를 쓰고, **span 상태 설명(status message)에도 예외 메시지**를 쓴다.
- 앱 예외 메시지에 검증 전 입력이 들어가 있었다: slot `SlotCommandConsumer`(필수 필드 누락 시 **메시지 본문 전체**, 키·slotId, eventType 헤더 값), referral `EquipmentDowntimeStartedConsumer`(eventType 헤더 값), referral `SlotResultConsumer`(`UUID.fromString` 실패 메시지의 eventId 헤더 값), institution `EquipmentAvailabilityConsumer`(`Enum.valueOf` 실패 메시지의 status 값).
- 라이브러리 예외 메시지에도 입력이 들어간다: Jackson 파싱 오류(입력 토큰 최대 256자), DB 제약 위반(행 값), spring-messaging 예외의 `toString()`(실패 메시지의 payload·헤더, 스택트레이스 첫 줄에 나타남).
- institution DLT 레코드에는 Spring Kafka 기본 헤더 `kafka_dlt-exception-message`·`kafka_dlt-exception-stacktrace`가 그대로 실렸다. slot·referral은 `excludeHeader(EX_MSG, EX_STACKTRACE)`로 새로 만들지는 않았지만, **원본 레코드에 이미 같은 이름의 헤더가 있으면 그대로 복사되어 남았다**(아래 근거).

**1차 방어선 — 애플리케이션**

| 위치 | 변경 |
|---|---|
| 컨슈머 4곳의 예외 메시지 | 입력값(본문·키·헤더 값)을 넣지 않는 고정 문구로 바꿨다. 예외 **유형은 그대로**(`IllegalArgumentException`)라 재시도 제외 분류와 DLT 이동은 바뀌지 않는다. `UUID.fromString`·`Enum.valueOf`는 미리 검사해 고정 문구의 같은 유형으로 던지고, 원래 예외를 cause로 잇지 않는다(cause 메시지도 스택트레이스에 남기 때문) |
| DLT 헤더(3개 서비스 공통) | `SanitizingDeadLetterPublishingRecoverer`: `excludeHeader(EX_MSG, EX_STACKTRACE)`로 이번 실패의 헤더를 만들지 않고, `createProducerRecord`에서 값·키 예외의 메시지·스택트레이스 헤더 4종을 **같은 이름 전부(중복 포함)** 지운다 |
| 실패 요약 `x-failure-summary` | institution에도 추가했다(slot·referral과 같은 형식). 업무 예외는 `BaseException errorCode=<코드> message=<ErrorCode 고정 문구>`, 그 외는 가장 안쪽 원인의 클래스 이름(+SQLState)만 쓴다. `SingleRecordHeader`로 원본에 같은 이름 헤더가 있어도 1개로 덮어쓴다 |

DLT 헤더를 `createProducerRecord`에서 지운 근거(spring-kafka 4.1.2 소스):

- `DeadLetterPublishingRecoverer.accept()`는 원본 헤더를 복사(`new RecordHeaders(record.headers().toArray())`)한 뒤 DLT 헤더를 더하고 `createProducerRecord(record, tp, headers, ...)`를 호출한다. 이 메서드는 Javadoc에서 "Subclasses can override this method to customize the producer record"로 안내하는 확장 지점이고, 모든 헤더(예외 헤더·원본 위치 헤더·`headersFunction`)가 정해진 **마지막 단계**다.
- `DeadLetterRecordManager.appendOrReplace()`는 `whichHeaders`에 포함된 헤더만 기존 값을 지우고(`stripPreviousExceptionHeaders`) 새로 쓴다. `excludeHeader`로 뺀 헤더는 아무 일도 하지 않으므로 **원본에서 복사된 값이 남는다.**
- 대안 `setExceptionHeadersCreator`도 복사된 헤더를 받으므로 지울 수는 있다. 다만 "기본 헤더를 모두 대신한다"는 계약이라 예외 클래스(FQCN)·원인 클래스 헤더를 직접 다시 만들어야 하고, `headersFunction`이 나중에 더하는 헤더는 거치지 않는다. 기본 동작을 그대로 쓰고 마지막에 지우는 방식을 택했다.
- 재시도 횟수·백오프·재시도 제외 예외·DLT 대상 토픽과 파티션·전송 방식·ACK는 바꾸지 않았다(기존 정책 테스트 그대로 통과).

| DLT 헤더 | 처리 |
|---|---|
| `kafka_dlt-exception-message`, `kafka_dlt-exception-stacktrace`, `kafka_dlt-key-exception-message`, `kafka_dlt-key-exception-stacktrace` | 만들지 않고, 원본에 있던 값도 모두 삭제 |
| `kafka_dlt-exception-fqcn`, `kafka_dlt-exception-cause-fqcn`, `kafka_dlt-original-*`(topic·partition·offset·timestamp·consumer group) | 유지 |
| 원본 헤더 `eventId`, `eventType`, `traceparent` | 유지 (DLT 저장·재처리, DLT 소비 span 연결) |
| `x-failure-summary` | 이번 실패의 요약 1개로 덮어씀 |
| 원본 key·payload | **그대로** (재처리 데이터) |

**2차 방어선 — Collector `transform/redact-exception`**

| 대상 | 처리 |
|---|---|
| span event 속성 `exception.message` | 값이 있으면 고정 문구 `redacted` |
| span event 속성 `exception.stacktrace` | 삭제 |
| span 상태 설명(`status.message`) | 값이 있으면 `redacted`. 상태 코드(ERROR)는 유지 |
| span 속성 `exception.message`·`exception.stacktrace` | 삭제(현재 계측은 쓰지 않지만 다른 계측이 쓸 수 있다) |
| 유지 | `exception.type`, 이벤트 이름·시각, 상태 코드, Trace·Span ID, 부모·자식 관계, 시작·종료 시각, 그 밖의 속성 |

- **업무 예외(`BaseException`)도 같은 규칙을 적용한다.** 현재 `BaseException`은 ErrorCode의 고정 문구만 메시지로 쓰지만, 클래스 이름만으로 앞으로도 메시지가 안전하다고 보장할 수 없다. 그래서 Trace에서는 업무 오류의 종류(ErrorCode)를 볼 수 없다. Kafka 실패는 DLT의 `x-failure-summary`와 DLT 저장 테이블(`failure_summary`), HTTP 오류는 응답 상태 코드와 서비스 로그로 확인한다. ErrorCode를 span 속성으로 남기려면 별도 계측이 필요해 이번 범위에서 제외했다.
- 조건은 값이 있는지만 본다. `exception.type`이 없거나 nil이어도, 한 span에 exception 이벤트가 여러 개여도, exception 이벤트 없이 ERROR 상태만 있어도 같은 규칙이 적용된다.
- span 구문과 span event 구문은 실행 단위(context)가 달라 다른 묶음으로 나눴다. `error_mode: propagate`(fail-closed), 파이프라인 순서 `memory_limiter → transform/redact-url → transform/redact-exception → batch`.
- **HTTP·Feign span에도 적용된다.** 예외로 끝난 HTTP 서버 span과 Feign 클라이언트 span의 상태 설명·예외 메시지가 `redacted`가 된다(예: Feign의 `Read timed out executing GET http://...`의 URL). HTTP 상태 코드·`http.url`·`exception.type`은 남는다.

**보호 범위와 한계(과장하지 않기 위해 명시)**

| 구간·데이터 | 이번 변경 후 |
|---|---|
| 앱 컨슈머 4곳이 만드는 예외 메시지 | 입력값 없음(앱에서 제거) |
| 라이브러리 예외 메시지·스택트레이스(Jackson, DB, spring-messaging 등) | **앱에서는 그대로 만들어진다.** Collector가 Tempo 저장 전에 지운다 |
| 앱 → Collector 전송 구간 | 라이브러리 예외 메시지는 원문 그대로 OTLP/HTTP(평문, Docker 내부 네트워크·loopback)로 Collector까지 간다. Collector 메모리에서만 처리되고 저장되지 않는다 |
| Collector를 거치지 않는 경로 | 보호하지 않는다(현재 Trace 전송 경로는 Collector 하나) |
| DLT 헤더 | 예외 메시지·스택트레이스 헤더 4종 제거(기존 값·중복 포함) |
| DLT 원본 payload·key, DLT 저장 테이블의 payload | **그대로 남는다.** 재처리에 필요한 원본이라 의도된 동작이다. 접근 통제는 Kafka·DB 권한으로 한다 |
| 로그 | **이번 범위 밖.** Spring Kafka `DefaultErrorHandler`·`DeadLetterPublishingRecoverer`의 자체 로그는 예외 스택을, Boot 기본 `LoggingProducerListener`는 전송 실패 시 key·payload 일부를 남길 수 있다(후속 이슈) |
| 이미 Tempo에 저장된 Trace | 바꾸지 않는다(§6.4와 같이 72시간 보관 후 만료) |
| 진단 정보 | 예외 메시지·스택트레이스가 Trace에서 사라진다. 실패 위치는 서비스 로그(traceId로 검색), DLT 이동 로그의 메시지 없는 스택(slot·referral `FailureLoggingRetryListener`), `exception.type`으로 찾는다 |
| fail-closed | 구문 실행 오류가 나면 그 데이터 묶음 전체가 Tempo로 가지 않는다(Trace 유실). 고정 문자열 대입·키 삭제만 써서 정상 상황에서는 오류가 나지 않는다 |

**검증**

- 단위 테스트: 컨슈머 예외 메시지·cause에 입력 마커가 없다(slot 3건, referral 2건). DLT 헤더: 원본에 2번씩 넣은 예외 헤더 4종·실패 요약에 마커를 넣어도 DLT 레코드에는 예외 헤더 0개, 요약 1개, 마커 0건이고, FQCN·원인 FQCN·원본 위치·`traceparent`·`eventId`·key·payload는 유지된다(3개 서비스). 수정 전 코드로 되돌리면 이 테스트들이 실패하는 것을 확인했다.
- 통합 테스트(Testcontainers Kafka·Postgres, 실제 `@KafkaListener` 경로): slot·institution에서 본문·상태 값·이전 예외 헤더에 마커를 넣어 DLT로 보냈을 때, 그 Trace의 모든 span(시도·DLT send·DLT process)의 상태 설명·속성·이벤트 속성과 DLT 헤더, DLT 저장 요약에 마커가 없다. DLT payload에는 마커가 그대로 있다(정상).
- Collector: `validate` 통과. 실제 설정 파일로 띄운 임시 Collector → 임시 Tempo에 가상 마커 31개를 넣은 span 10개(ERROR+exception, BaseException, `exception.type` 없음·nil, exception 이벤트 2개+일반 이벤트, 이벤트 없는 ERROR, span 속성 exception.*, Feign 형태의 HTTP 오류, 정상 span, URL 쿼리)를 보내 Tempo 원본 JSON 전체에서 마커 0건. Trace·Span·부모 ID·시각·상태 코드·`exception.type`·일반 이벤트 유지, URL 쿼리 제거(redact-url 회귀 없음).
- 로컬 전체 실행(앱 4개 + Kafka + Postgres + Collector + Tempo, 기존 로컬 데이터와 분리한 별도 compose 프로젝트, 가상 데이터): 가상 마커를 넣은 실패 메시지 5종(slot 필수 필드 누락+이전 예외 헤더 중복, slot JSON 파싱 오류, referral eventId 형식 오류, referral eventType 헤더 누락(spring-messaging 예외), institution 알 수 없는 상태 값)과 정상 예약 Saga를 실행했다.
  - Tempo 원본 Trace JSON 8건 전체에서 마커 0건, `stacktrace` 문자열 0건. ERROR span의 상태 설명·`exception.message`는 `redacted`, `exception.type`은 원래 클래스(Jackson·spring-messaging 포함) 유지.
  - 정상 예약 Saga: `CONFIRMED`, span 21개, 4개 서비스, 루트 1개(§8.2와 같음), ERROR span 0개.
  - DLT 토픽 5건: 예외 메시지·스택트레이스 헤더 0개, `x-failure-summary` 1개(클래스 이름), FQCN·원인 FQCN·`traceparent` 유지, payload에는 마커가 그대로 있음(정상). referral eventId 형식 오류 건은 **입력 자체가 `eventId` 헤더였으므로 DLT의 원본 `eventId` 헤더에 마커가 남는다**(원본 헤더는 재처리를 위해 그대로 복사하는 설계, 보호 대상 아님).
  - DLT 저장 테이블(slot·referral) 4건: `failure_summary`는 클래스 이름만, payload에는 마커가 그대로 있다. 모든 컨슈머 그룹 lag 0(DLT 이동 후 커밋).

## 7. 불필요한 Trace 수집 개선

### 7.1 무엇이 많았나

유휴 상태(요청 없음) 2분 동안 생긴 Trace의 78%가 **1초마다 실행되는 Outbox 폴링** 스케줄러였습니다. 나머지는 Docker 헬스체크와 Prometheus 수집(`/actuator/*`), Eureka 레지스트리 통신, Redis 헬스체크(`INFO`)였습니다.

### 7.2 왜 `ObservationPredicate`가 아니라 `SpanExportingPredicate`인가

| 방식 | 판단 시점 | 메트릭 | 채택 |
|---|---|---|---|
| `ObservationPredicate` | Observation 생성 | **함께 사라짐** | ✗ |
| OTel `Sampler` | span 시작 | 유지 | ✗ (불가) |
| Collector `filter` | 전송 이후 | 유지 | ✗ (전송 비용은 그대로) |
| **`SpanExportingPredicate`** | span 종료 후 export 직전 | 유지 | ✅ |

- `ObservationPredicate`로 actuator Observation을 끄면 `http_server_requests_seconds`도 사라진다. Grafana 경보의 5xx 비율 분모(`docker/grafana/provisioning/alerting/rules.yml`)가 actuator 요청을 포함하고 있어 **경보 동작이 바뀐다.**
- OTel `Sampler`는 span 시작 시점에 판단하는데, Micrometer는 span 이름·속성을 Observation **종료 시점**에 넣는다(`DefaultTracingObservationHandler#onStart/onStop`). 그래서 시작 시점에는 `/actuator/health`인지 알 수 없다.
- `SpanExportingPredicate`는 Spring Boot가 export 경로(`CompositeSpanExporter`)에 자동 연결한다. span 생성, 메트릭, 로그의 traceId, 다음 서비스로의 전파는 그대로 두고 **Tempo 저장만** 막는다.

### 7.3 제외 규칙(`InfrastructureSpanExportingPredicate`, gateway·institution·slot·referral 동일)

**부모가 없는 루트 span이면서 아래 조건에 해당할 때만** 제외합니다. 업무 Trace 안에 들어간 span은 조건이 같아도 남기고, **오류가 기록된 span은 항상 보냅니다**(예: Outbox 폴링 중 DB 예외).

| 대상 | 조건 |
|---|---|
| actuator 요청 | SERVER span, `uri` 또는 `http.url`이 `/actuator`로 시작 |
| Outbox 폴링 | `code.function=publish`, `code.namespace`가 `.OutboxPublisher`로 끝남 |
| Eureka 레지스트리 통신 | CLIENT span, `client.name=eureka-server` 또는 URL에 `/eureka/` |
| Redis 헬스체크 | CLIENT span, `db.system=redis`, `db.operation=INFO` |

Eureka 서버는 업무 경로에 없고 레지스트리 요청만 받으므로 `docker-compose.app.yml`에서 `TRACING_EXPORT_ENABLED: "false"`로 전송을 껐습니다. Gateway의 Eureka 호출 span(부모)과 eureka-server span(자식)이 연결되어 있어서, 한쪽만 끄면 부모 없는 Trace가 생기므로 둘 다 제외했습니다.

**유지한 업무 스케줄러:** HOLD 만료, 장애 후속 처리, 장비 중단 수명주기, 예약 정합성 점검, 재조정 기한 만료.

### 7.4 측정 결과

**측정 조건:**
- 로컬 Docker Compose, 5개 앱 모두 healthy, 외부 요청 없는 **유휴 상태 120초**
- **샘플링 비율 1.0** (변경 전후 동일)
- Tempo distributor 수신 span 카운터 증가량과 Tempo 검색 API의 루트 Trace 수로 측정(같은 스크립트)
- 변경 후 측정은 컨테이너 교체 후 60초 안정화 뒤 시작

| 항목 | 변경 전 | 변경 후 | 변화 |
|---|---|---|---|
| Trace(루트 기준) | **1,267건** | **132건** | **−89.6%** |
| Span | **1,539개** | **161개** | −89.5% |

| 루트 span | 전 | 후 |
|---|---|---|
| Outbox 폴링(referral, slot) | 988 | 0 |
| actuator health·prometheus | 84 | 0 |
| Eureka(서버, Gateway 클라이언트) | 59 | 0 |
| Redis INFO | 10 | 0 |
| 장비 중단 수명주기 tick | 101 | 101 (유지) |
| 장애 후속 처리 | 20 | 20 (유지) |
| HOLD 만료 | 10 | 10 (유지) |
| 예약 정합성 점검 | 2 | 1 (유지, 실행 주기 차이) |

최종 회귀 시점에 같은 조건으로 다시 측정한 결과도 132건, 162 span으로 재현되었습니다.

> **측정하지 않은 항목:** CPU·메모리 사용량, Tempo 저장 용량, API 응답 시간의 변화는 측정하지 않았습니다. Trace 수가 줄어든 만큼 저장·전송량이 줄 것으로 **추정**되지만, 성과 수치로 제시하지 않습니다.

## 8. 검증 결과

### 8.1 자동화 테스트(JDK 21, 각 서비스 Gradle Wrapper)

| 서비스 | 결과 | 이번 작업에서 추가한 주요 테스트 |
|---|---|---|
| eureka-server | 1개 통과 | — |
| gateway-service | 45개 통과 | Convention 단위 테스트, 실제 라우팅 통합 테스트(쿼리 전달·span 속성·부모 관계·메트릭), Predicate |
| institution-service | 104개 통과 | Predicate |
| slot-service | 333개 통과, 1개 건너뜀 | DLT 팩토리 단위·Kafka 통합(Testcontainers), Outbox 부모 결정, Predicate |
| referral-service | 1,200개 통과 | 위와 같음 |
| **합계** | **1,683개, 실패 0** | 건너뜀 1개는 `MEASURE=true`일 때만 실행하는 기존 측정 테스트 |

DLT 재처리 Trace 연결(§5.1) 이후 slot·referral 전체 테스트를 다시 실행한 결과(2026-12-17, 두 서비스만 실행):

| 서비스 | 전체 | 통과 | 건너뜀 | 실패 |
|---|---|---|---|---|
| slot-service | 409 | 408 | 1 | 0 |
| referral-service | 1,269 | 1,269 | 0 | 0 |
| **합계** | **1,678** | **1,677** | **1** | **0** |

### 8.2 업무 시나리오 Trace(로컬, 가상 데이터)

| 시나리오 | 업무 결과 | Trace |
|---|---|---|
| 정상 예약 Saga | `CONFIRMED` | span 21개, 4개 서비스, **루트 1개**(Gateway → referral → Feign 3회 → Outbox → Kafka 왕복 2회) |
| 장비 장애 등록 | 대상 예약 `NEEDS_RESCHEDULE`, 빈 슬롯 차단 | span 13개, institution(`equipment-availability`)·referral(`equipment-events`)로 분기 |
| 장애 복구 등록 | 성공 | span 10개 |
| 재예약 | 같은 의뢰 ID, 예약 시도 `1 BLOCKED → 2 CONFIRMED` | span 21개 |
| 동시 요청 실패 | 한 건 `FAILED`(SlotHoldFailed) | span 15개(업무 실패라 ERROR 상태 아님) |
| 취소(보상) | 성공 | span 6개 |
| 소비 실패 → DLT | DLT 테이블 저장 | 소비 ERROR → DLT send → DLT process, 하나의 Trace |
| 환자명·연락처 검색 | 필터 정상(1건) | `http.uri`에 path만 남음 |
| DLT 관리자 재처리(§5.1) | `REPROCESSED`, 재실패 시 새 DLT 행 | 관리자 Trace(Gateway 루트) 안에 `dead-letter reprocess` → 재발행 → 재소비, 최초 실패 DLT send span으로 Span Link |

### 8.3 운영 안정성

| 항목 | 결과 |
|---|---|
| Collector 중단 중 업무 처리 | 예약 `CONFIRMED`, 조회 200(16~19ms). Export 스레드에서만 `Failed to export spans` 오류 로그. 재기동 후 즉시 Trace 수집 재개 |
| Tempo 재기동 후 데이터 | 재기동 전 Trace(세션 초기·최신) 모두 조회됨(named volume 유지) |
| Prometheus | 5개 대상 `up=1`. actuator 요청, `tasks_scheduled_execution`, Gateway `http_client_requests`(`http_uri` 태그 없음), `outbox_publish_wait` 모두 유지 |
| Tempo 보관 기간 | 실제 적용값 72h(override가 전역값보다 우선, Tempo v3.1.1 `tempodb/retention.go`). 72시간 뒤 실제 삭제는 관찰하지 않음 |
| ARM64 | 참조 이미지 11개 모두 arm64 제공, 빌드 이미지 linux/arm64 |

## 9. Grafana Tempo와 TraceQL 사용 방법

### 9.1 조회 경로

- Grafana(`http://localhost:3000`) → **Explore** → 데이터소스 **Tempo** → `TraceQL` 탭
- Trace ID로 바로 조회: 로그의 `[traceId-spanId]` 앞부분 32자리를 Explore의 `Trace ID` 검색에 입력
- Tempo HTTP 포트(3200)는 호스트에 공개하지 않습니다. Grafana를 통해 조회합니다.

### 9.2 자주 쓰는 TraceQL

```text
# 특정 의뢰 API 요청
{ resource.service.name = "referral-service" && span.http.url = "/api/v1/referrals" }

# 오류가 난 span
{ status = error }

# Kafka 소비 실패와 DLT 이동 (발행 span은 messaging.destination.name, 소비 span은 messaging.source.name 속성을 쓴다)
{ span.messaging.destination.name =~ ".*-dlt" }
{ span.messaging.source.name =~ ".*-dlt" }
{ name =~ ".*-dlt process" }

# 500ms보다 오래 걸린 Gateway 요청
{ resource.service.name = "gateway-service" && kind = server && duration > 500ms }

# Outbox 발행 구간
{ name = "outbox publish" }

# 장비 장애 이벤트 전파 (발행 · 소비)
{ span.messaging.destination.name = "equipment-events" }
{ span.messaging.source.name = "equipment-events" }

# Feign 네트워크 오류(연결 거부·타임아웃 등). HTTP 4xx·5xx 응답은 UNSET이라 span.http.status_code로 따로 본다 (§4.1)
{ kind = client && status = error && span.http.status_code = "CLIENT_ERROR" }

# DLT 재처리(§5.1): 재처리 span 전체 / 최초 실패 Trace(traceId)를 Link한 재처리 찾기 / 특정 DLT send span을 Link한 재처리
{ name = "dead-letter reprocess" }
{ name = "dead-letter reprocess" && link:traceID != nil }
{ link:traceID = "<최초 실패 traceId>" }
{ link:spanID = "<DB trace_parent의 3번째 칸(span ID)>" }
# 재발행에 실패한 재처리
{ name = "dead-letter reprocess" && status = error }

# [점검] URL 속성에 쿼리스트링이 남은 span (0건이어야 정상)
{ span.http.uri =~ ".*[?].*" || span.url.full =~ ".*[?].*" || span.http.target =~ ".*[?].*" }
```

### 9.3 장애 분석 순서(예시)

1. 사용자 오류 응답이나 경보 시각을 기준으로 해당 서비스 로그에서 traceId를 찾는다.
2. Tempo에서 traceId로 전체 흐름을 열고, ERROR span과 가장 긴 span을 찾는다.
3. Kafka 구간은 `send` → `process` 사이 간격으로 소비 지연을, `outbox publish` 시작 시각으로 Outbox 대기를 구분한다.
4. 의뢰 상태가 기대와 다르면 `slot-results process` span의 하위 `outbox publish`가 있는지(다음 명령이 나갔는지) 확인한다.
5. DLT 재처리 Trace는 `dead-letter reprocess` span의 Link로 최초 실패 Trace를 연다. 반대로 최초 실패에서 재처리를 찾을 때는 DB `trace_parent`의 traceId로 `{ link:traceID = "..." }`를 조회한다.

## 10. 실행 환경별 설정

| 환경변수 | 기본값(application.yml) | 로컬 IDE 실행 | Docker 실행(`docker-compose.app.yml`) |
|---|---|---|---|
| `TRACING_EXPORT_ENABLED` | `false` | 전송 안 함. 필요하면 `.env`에서 `true` | `true` (eureka-server만 `false`) |
| `OTEL_TRACES_ENDPOINT` | `http://localhost:4318/v1/traces` | 기본값 사용. Collector가 `127.0.0.1:4318`로 열려 있음 | `http://otel-collector:4318/v1/traces` |
| `TRACING_SAMPLING_PROBABILITY` | `1.0` | `1.0` | `${TRACING_SAMPLING_PROBABILITY:-1.0}` |

- 모든 앱 서비스는 `x-tracing-env` 앵커 하나로 같은 값을 받습니다(Gateway 포함).
- `.env.example`에 변수와 설명을 주석 상태로 추가했습니다. 빈 값으로 두면 앱이 `.env`를 함께 읽어 숫자 변환에 실패할 수 있으므로, 필요할 때만 주석을 풉니다.
- **샘플링:** 요청이 처음 들어온 서비스(보통 Gateway)가 비율로 결정하고, 다음 서비스는 `traceparent`의 결정을 따릅니다(Parent-based). 로컬 검증은 1.0을 유지합니다. **운영 비율은 아직 정하지 않았으며**, 운영 부하 측정 후 환경변수로 조정합니다.

```bash
# 전체 실행 (인프라 + 앱)
docker compose -f docker-compose.yml -f docker-compose.app.yml up -d --build

# Collector 설정만 바꾼 경우 (단일 파일 bind mount라 restart가 아니라 재생성)
docker compose -f docker-compose.yml -f docker-compose.app.yml up -d --no-deps --force-recreate otel-collector

# Collector 설정 문법(OTTL 포함) 검증
docker run --rm -v "$PWD/docker/otel/otel-collector.yml:/c.yaml:ro" otel/opentelemetry-collector:0.166.0 validate --config=/c.yaml
```

## 11. 검증하지 못한 항목과 후속 개선

**검증하지 못한 항목**

- 운영(EC2) 환경 배포와 검증
- 도입 전후 CPU·메모리·API 응답 시간 비교
- ~~Kafka 재시도(backoff) 시도별 span 구조~~ → Testcontainers 통합 테스트로 검증 (`SlotCommandRetryTracingIntegrationTest` 등, 시도마다 같은 부모의 형제 consumer span, DLT send는 마지막 시도의 자식)
- Tempo 72시간 보관 후 실제 삭제
- Grafana UI에서 Span Link를 눌러 연결된 Trace로 이동하는 화면 동작(§5.1). Grafana Tempo 데이터소스 프록시 API로 재처리 Trace(Link 포함)와 연결된 원본 Trace 조회까지만 확인했다
- 로컬 E2E에서 slot·referral 재소비 성공 경로(§5.1, 통합 테스트로만 확인)
- 운영 DB에 수동 SQL 적용(§5.1, 로컬 격리 DB에서만 적용)
- 운영 샘플링 비율

**발견한 제약(이번 범위에서 수정하지 않음)**

- ~~feign-micrometer 13.6.1의 `MicrometerObservationCapability`는 `FeignException`만 잡아 `IOException`이면 Feign CLIENT span이 남지 않는다~~ → slot·referral에서 Feign 13.13으로 고정해 해결(§4.1). HTTP 4xx·5xx span 상태(`UNSET`)와 디코더 단계 `IOException`은 그대로다.
- 장애 후속 처리 스케줄러 Trace는 원래 장애 등록 Trace와 연결되지 않는다(스케줄러가 새 루트를 연다).
- 남은 유휴 Trace의 약 76%는 장비 중단 수명주기 tick이다(업무 스케줄러라 유지).

- Kafka 예외 정보 보호(§6.5)는 Trace와 DLT 헤더까지다. 로그(Spring Kafka 오류 처리 로그의 예외 스택, `LoggingProducerListener`의 전송 실패 key·payload)는 별도로 점검한다.
- Trace에서 업무 오류 종류(ErrorCode)는 보이지 않는다(§6.5). 필요하면 고정 값만 쓰는 span 속성 계측을 따로 검토한다.
- 관리자 API의 HTTP span(`http.url`·`http.uri`)에는 경로 변수(deadLetterId 등)가 그대로 남는다. 다른 API의 경로 변수와 같은 기존 정책이며, 재처리 span에는 넣지 않았다.
- 재처리 span이 끝난 뒤 DB 커밋이 실패하면 메시지는 재발행됐는데 행은 PENDING으로 남을 수 있다(기존 동작, §5.1).

**후속 개선 후보:** 로그 전반의 민감 정보 점검(`LoggingProducerListener` 포함), 장애 후속 처리 Trace 연결(`p_incident_referrals` 스키마 변경 필요), Prometheus Exemplar·Tempo Service Graph, Loki·Alloy 로그 연동, Feign 디코더 단계 `IOException`의 오류 기록과 HTTP 응답 상태(4xx·5xx)의 span 상태 반영 검토, Spring Cloud BOM이 Feign 13.13 이상을 관리하면 버전 고정 제거(§4.1), JDK `HttpURLConnection`의 연결 끊김 시 내부 재전송(POST 포함) 영향 점검, 수명주기 tick 최적화, 서비스 메모리 한도 조정, OpenAPI 문서 불일치 수정.

## 12. 참고 자료

- [Spring Boot — Tracing](https://docs.spring.io/spring-boot/reference/actuator/tracing.html)
- [Micrometer Tracing](https://docs.micrometer.io/tracing/reference/)
- [Spring Cloud Gateway — Observability](https://docs.spring.io/spring-cloud-gateway/reference/spring-cloud-gateway-server-webflux/observability.html)
- [Spring for Apache Kafka — Observation](https://docs.spring.io/spring-kafka/reference/kafka/micrometer.html)
- [OpenTelemetry Collector — Transform processor](https://github.com/open-telemetry/opentelemetry-collector-contrib/tree/main/processor/transformprocessor)
- [OTTL Functions](https://github.com/open-telemetry/opentelemetry-collector-contrib/tree/main/pkg/ottl/ottlfuncs)
- [Grafana Tempo — TraceQL](https://grafana.com/docs/tempo/latest/traceql/)
- [W3C Trace Context](https://www.w3.org/TR/trace-context/)
