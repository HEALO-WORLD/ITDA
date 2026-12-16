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
        R[otlp receiver] --> ML[memory_limiter] --> TR["transform/redact-url<br/>(URL 쿼리 제거)"] --> B[batch] --> E[otlp_http]
    end
    E --> TEMPO[("Grafana Tempo 3.1.1<br/>보관 72h")]
    TEMPO --> GF[Grafana 13.2.4<br/>Tempo 데이터소스]
    PROM[Prometheus] -- "/actuator/prometheus (기존 유지)" --> Apps
```

| 구성 요소 | 역할 | 설정 파일 |
|---|---|---|
| Micrometer Observation + Tracing(OTel bridge) | HTTP 서버·클라이언트, Feign, Kafka, `@Scheduled` 계측. 하나의 Observation이 **메트릭과 span을 함께** 만든다 | 각 서비스 `build.gradle`, `application.yml` |
| OpenTelemetry Collector | 수신 → 메모리 보호 → 민감 URL 정리 → 배치 → Tempo 전송 | `docker/otel/otel-collector.yml` |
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

## 5. DLT Consumer 계측 개선

**문제:** DLT 전용 리스너 팩토리(`deadLetterListenerContainerFactory`)는 Boot 기본 팩토리가 아니라 직접 만든 팩토리라 `observation-enabled`가 적용되지 않았습니다. 실패 메시지가 DLT로 이동하는 데까지만 Trace에 보였고, **DLT 소비와 저장 구간은 보이지 않았습니다.**

**개선:** slot·referral의 DLT 팩토리에 두 가지만 명시적으로 적용했습니다.

```java
factory.getContainerProperties().setObservationEnabled(kafkaProperties.getListener().isObservationEnabled());
factory.setRecordInterceptor(mdcRecordInterceptor);   // 로그 MDC에 eventId·eventType
```

Boot의 `ConcurrentKafkaListenerContainerFactoryConfigurer`로 설정을 통째로 적용하지 않은 이유는, `ack-mode`·`auto-startup` 등 DLT 팩토리의 기존 동작(기본 ack mode BATCH, 10초 간격 무한 재시도 오류 처리)까지 바뀌기 때문입니다.

**결과(실행 검증):** `slot-results process(ERROR) → slot-results-dlt send → slot-results-dlt process`가 하나의 Trace로 이어지고, DLT 저장 테이블(`p_dead_letter_events`)에도 저장됩니다. slot의 `slot-commands-dlt`도 같은 결과입니다.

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

- 위 키 이외의 속성, span 이름, span event·예외 메시지, resource 속성 안의 민감 정보
- 경로(path) 자체에 들어간 개인정보(현재 API는 ID만 path에 사용)
- Collector를 거치지 않고 다른 경로로 전송되는 데이터, 로그(로그는 별도 점검 필요)
- Feign 템플릿 URL의 쿼리 **이름**(`?role={role}`)도 함께 제거된다(값이 아니므로 정보 손실이 작아 규칙 단순화를 택함)

### 6.4 수정 전 데이터 처리

수정 전에 생성된 **테스트 Trace(가상 환자명 포함)는 삭제하지 않았습니다.** Tempo 보관 정책(72시간)에 따라 만료됩니다. 수정 시점 이후 데이터만 TraceQL로 따로 조회해 검증했습니다(§9.2 예시).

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

# [점검] URL 속성에 쿼리스트링이 남은 span (0건이어야 정상)
{ span.http.uri =~ ".*[?].*" || span.url.full =~ ".*[?].*" || span.http.target =~ ".*[?].*" }
```

### 9.3 장애 분석 순서(예시)

1. 사용자 오류 응답이나 경보 시각을 기준으로 해당 서비스 로그에서 traceId를 찾는다.
2. Tempo에서 traceId로 전체 흐름을 열고, ERROR span과 가장 긴 span을 찾는다.
3. Kafka 구간은 `send` → `process` 사이 간격으로 소비 지연을, `outbox publish` 시작 시각으로 Outbox 대기를 구분한다.
4. 의뢰 상태가 기대와 다르면 `slot-results process` span의 하위 `outbox publish`가 있는지(다음 명령이 나갔는지) 확인한다.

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
- 운영 샘플링 비율

**발견한 제약(이번 범위에서 수정하지 않음)**

- feign-micrometer 13.6.1의 `MicrometerObservationCapability`는 `FeignException`만 잡는다. 연결 거부 같은 `IOException`이 나면 Feign CLIENT span이 종료되지 않아 Trace에 남지 않는다. 이때도 호출한 서비스의 SERVER span(503)과 로그의 traceId로는 추적할 수 있다.
- 장애 후속 처리 스케줄러 Trace는 원래 장애 등록 Trace와 연결되지 않는다(스케줄러가 새 루트를 연다).
- 남은 유휴 Trace의 약 76%는 장비 중단 수명주기 tick이다(업무 스케줄러라 유지).

**후속 개선 후보:** 장애 후속 처리 Trace 연결(`p_incident_referrals` 스키마 변경 필요), DLT 재처리 시 원래 Trace 연결, Prometheus Exemplar·Tempo Service Graph, Loki·Alloy 로그 연동, Feign 연결 실패 span 보완, 수명주기 tick 최적화, 서비스 메모리 한도 조정, OpenAPI 문서 불일치 수정.

## 12. 참고 자료

- [Spring Boot — Tracing](https://docs.spring.io/spring-boot/reference/actuator/tracing.html)
- [Micrometer Tracing](https://docs.micrometer.io/tracing/reference/)
- [Spring Cloud Gateway — Observability](https://docs.spring.io/spring-cloud-gateway/reference/spring-cloud-gateway-server-webflux/observability.html)
- [Spring for Apache Kafka — Observation](https://docs.spring.io/spring-kafka/reference/kafka/micrometer.html)
- [OpenTelemetry Collector — Transform processor](https://github.com/open-telemetry/opentelemetry-collector-contrib/tree/main/processor/transformprocessor)
- [OTTL Functions](https://github.com/open-telemetry/opentelemetry-collector-contrib/tree/main/pkg/ottl/ottlfuncs)
- [Grafana Tempo — TraceQL](https://grafana.com/docs/tempo/latest/traceql/)
- [W3C Trace Context](https://www.w3.org/TR/trace-context/)
