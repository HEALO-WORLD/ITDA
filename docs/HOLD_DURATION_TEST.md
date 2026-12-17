# IT:DA — 슬롯 HOLD 5분 적정성 검증

> 슬롯 HOLD(선점) 유지 시간 5분이 충분한지 예약 Saga 전체를 실제로 돌려서 측정한 기록입니다.
>
> **기준:** 2026-12-17 EC2 배포 환경에서 측정

## 목차

1. [검증 목표와 결론](#1-검증-목표와-결론)
2. [측정 방법](#2-측정-방법)
3. [테스트 환경](#3-테스트-환경)
4. [측정 결과](#4-측정-결과)
5. [발견 사항](#5-발견-사항)
6. [한계와 후속 과제](#6-한계와-후속-과제)
7. [재현 방법](#7-재현-방법)

---

## 1. 검증 목표와 결론

### 1.1 HOLD 5분이란

검사 의뢰를 만들면 슬롯은 먼저 `HELD`(선점)가 되고, 이어서 `BOOKED`(확정)가 됩니다. `HELD` 상태는 5분 동안 유지되고 그 안에 확정되지 않으면 만료(`HOLD_EXPIRED`)되어 슬롯이 풀립니다.

- `Slot.HOLD_DURATION = Duration.ofMinutes(5)`
- 만료 스캔은 10초 간격이라 실제로는 5분 ~ 5분 10초 뒤에 풀립니다.

이 5분은 사람이 고민하는 시간이 아닙니다. referral-service는 `SlotHeld`를 받으면 확인 단계 없이 바로 `BookSlot`을 보냅니다. 그래서 5분은 시스템이 아래 왕복을 한 바퀴 도는 시간을 기다립니다.

```
[slot]     HoldRequested 소비 → 슬롯 HELD                             ─┐
[slot]     SlotHeld를 Outbox에 저장 → Kafka 발행                        │ HOLD 사용 시간
[referral] SlotHeld 소비 → 예약 HELD → BookSlot을 Outbox에 저장 → 발행   │ (300초 안에 끝나야 함)
[slot]     BookSlot 소비 → 슬롯 BOOKED                                ─┘
```

> **Outbox**: 이벤트를 DB 테이블에 먼저 저장하고 스케줄러가 0.2초마다 꺼내 Kafka로 보내는 방식입니다. DB 저장과 이벤트 발행이 어긋나지 않게 합니다.

5분이 적절한지는 양쪽에서 따질 수 있습니다.

| 너무 짧으면 | 너무 길면 |
| --- | --- |
| 부하가 몰려 `BookSlot`이 늦게 오면 **정상 예약이 만료로 실패**합니다 | Saga가 멈췄을 때 **슬롯이 아무도 못 쓰는 채로 오래 잠깁니다** |

이번 검증은 왼쪽 즉 "5분이 충분한가"를 확인합니다.

### 1.2 결론: 5분은 충분합니다

| 항목 | 값 |
| --- | --- |
| 평소 최대 사용 시간 (처리량 한계 이하) | **1.434초** |
| 재배포 때 서비스가 멈춘 시간 (최대) | **68.7초** |
| **합계** | **70.1초 ≤ 300초** → 약 230초 여유 |
| 유효 12회차 동안 HOLD 만료 | **0건** |

- 처리량 한계(초당 30 ~ 35건) 이하에서는 HOLD → 확정이 **1.5초 안**에 끝납니다. p95는 0.5초대입니다.
- 서비스 하나를 재배포하면 그 순간 HOLD된 예약이 **약 52 ~ 55초** 기다립니다. 재배포 한 번은 5분 안에 넉넉히 들어옵니다.
- HOLD 시간을 줄일지는 이번 범위가 아닙니다. 줄이려면 1, 3, 5분을 비교하는 테스트로 따로 판단합니다.

---

## 2. 측정 방법

### 2.1 지표: HOLD 사용 시간

> HOLD 사용 시간 = 슬롯이 `HELD`가 된 시각 → 같은 예약으로 `BOOKED`가 된 시각

- 두 시각 모두 `slot_db.p_slot_status_histories`(슬롯 상태 이력)에 남습니다.
- 두 시각 모두 slot-service가 기록합니다. 그래서 서버 간 시계 차이가 섞이지 않습니다.
- 서비스 코드는 바꾸지 않고 기존 이력 테이블만 읽었습니다.

### 2.2 시나리오

| 시나리오 | 부하 | 목적 |
| --- | --- | --- |
| ① 낮은 부하 | 초당 2건, 3분 | 한가할 때 사용 시간 (기준값, ③과 비교용) |
| ② 단계적 증가 | 초당 5 → 10 → 20 → 30 → 40건, 단계마다 1분 | 처리량 한계 근처 · 초과에서의 사용 시간 |
| ③-r referral 재배포 | ①과 같은 부하. 시작 약 100초 뒤 referral-service 재생성 | 배포 때 서비스가 멈추는 시간 |
| ③-s slot 재배포 | ①과 같은 부하. 시작 약 100초 뒤 slot-service 재생성 | 위와 같음 |

- 각 시나리오는 3회씩 반복했습니다. 회차마다 슬롯과 예약 데이터를 초기화했습니다.
- 재배포는 `docker compose up -d --force-recreate <서비스>`로 흉내 냈습니다. 실제 배포처럼 컨테이너를 지우고 새로 만듭니다. 이미지 빌드 시간은 빠집니다.
- ③은 두 서비스를 따로 측정했습니다. 둘 중 하나만 멈춰도 HOLD → 확정 왕복이 멈추기 때문입니다.

### 2.3 판단 기준: 더하기 기준

> 평소 최대 사용 시간 + 멈춤 시간 ≤ 300초 → 5분은 충분하다

| 값 | 구하는 곳 |
| --- | --- |
| 평소 최대 사용 시간 | ②에서 처리량 한계 이하 구간의 최대값. 3회 중 가장 큰 값 |
| 멈춤 시간 | ③에서 **서비스가 꺼져 있던 시간**. 3회 × 2개 시나리오 중 가장 큰 값 |

**더하기 기준을 쓴 이유**

- HOLD가 만료되는 실제 원인은 재배포처럼 **수십 초 동안 통째로 멈추는 일**입니다.
- 이런 멈춤은 평소 사용 시간과 상관없이 생깁니다. 평소 최대가 2초여도 배포로 1분 멈추면 HOLD는 1분 넘게 기다립니다.
- 그래서 흔히 쓰는 "최대값의 몇 배" 같은 여유 배수 대신 실제로 잰 멈춤 시간을 더했습니다.
- 측정 결과도 이를 뒷받침했습니다. 가장 오래 기다린 HOLD(55.061초)는 평소 최대(1.434초)의 약 38배였습니다(4장). 배수로 여유를 잡았다면 이 대기를 설명하지 못합니다.

**멈춤 시간을 "서비스가 꺼져 있던 시간"으로 잰 이유**

- 서비스가 꺼져 있으면 의뢰 생성이 실패해서 새 HOLD 자체가 생기지 않습니다.
- 오래 기다리는 HOLD는 "HOLD된 직후 확정되기 전에 서비스가 꺼진" 예약뿐입니다. 이런 예약은 우연히 걸려야 측정됩니다.
- 그래서 우연에 맡기지 않고 최악의 경우인 "서비스가 꺼져 있던 시간"을 직접 쟀습니다.
- 측정 방법: 연속된 HOLD 사이 간격 중 가장 긴 것을 찾습니다(`result-hold-usage.sql` 5번 쿼리, `stopped_s`).

---

## 3. 테스트 환경

| 구분 | 조건                                                                                               |
| --- |--------------------------------------------------------------------------------------------------|
| 서버 | AWS EC2 t4g.large 단일 인스턴스 (ARM vCPU 2개, 메모리 약 7.6GiB)                                            |
| 서비스 코드 | `main` 커밋 `3dce5ed`                                                                              |
| 실행 | 모든 서비스를 Docker Compose로 실행. k6도 같은 서버 안에서 Docker로 실행                                             |
| 데이터 | 부하 테스트 전용 슬롯 10,000개 (워밍업 0 ~ 999번, 본 측정 1000번 ~). 워밍업 30초                                       |
| 측정 도구 | k6 (`load-test/k6/reservation-saga.js`), 슬롯 상태 이력 조회 SQL (`load-test/sql/result-hold-usage.sql`) |
| Swap 사용 | 0 ~ 2.0MiB → 4.0MiB (측정 전 → 후, 메모리 7.6GiB에 비해 매우 작아 결과에 영향 없음)                                   |
| CPU 크레딧 | 잔액 최저 약 28개로 0에 닿지 않아 CPU 제한 없음                                                                  |
| GC 정지 최대 | slot-service 0.419초, referral-service 0.370초 (측정 2시간 중 한 번에 가장 오래 멈춘 시간)                         |

---

## 4. 측정 결과

모든 시간 단위는 초입니다. 모든 회차에서 HOLD 수와 BOOK 수가 같았고 만료는 0건이었습니다.

### 4.1 ① 낮은 부하 (초당 2건)

| 회차 | 예약 | p50 | p95 | p99 | 최대 |
| --- | --- | --- | --- | --- | --- |
| 1 | 361 | 0.209 | 0.415 | 0.420 | 0.426 |
| 2 | 361 | 0.209 | 0.406 | 0.414 | 0.459 |
| 3 | 361 | 0.209 | 0.409 | 0.415 | 0.420 |

### 4.2 ② 단계적 증가 (초당 5 → 40건)

| 회차 | 예약 | p50 | p95 | p99 | 전체 최대 | 한계 이하(≤ 30건/초) 최대 |
| --- | --- | --- | --- | --- | --- | --- |
| 1 | 7,174 | 0.450 | 2.143 | 3.290 | 3.690 | **1.434** |
| 2 | 7,174 | 0.449 | 1.725 | 3.005 | 4.349 | 1.002 |
| 3 | 7,174 | 0.453 | 3.625 | 4.431 | 5.199 | 0.730 |

부하별 HOLD 사용 시간 (30초 구간, 3회 범위)

| 부하 (초당) | p95 | 최대 | 상태 |
| --- | --- | --- | --- |
| 5 ~ 12건 | 0.23 ~ 0.48 | 0.44 ~ 0.66 | 여유 |
| 20건 | 0.49 ~ 0.51 | 0.55 ~ 1.43 | 여유 |
| 28 ~ 30건 | 0.52 ~ 0.56 | 0.60 ~ 1.00 | 여유 |
| 35건 | 0.96 ~ 1.40 | 1.25 ~ 1.82 | 늘기 시작 |
| 38 ~ 40건 | 1.18 ~ 4.48 | 1.39 ~ 5.20 | 구간마다 계속 늘어남 → **한계 초과** |

- 처리량 한계는 3회 모두 **초당 30 ~ 35건** 사이였습니다.
- 의뢰 생성 → 확정 시간(referral 쪽 측정)도 3회 모두 35건/초 구간에서 p95가 약 1초 → 1.8 ~ 2.7초로 튀었습니다. 두 측정이 같은 지점을 가리킵니다.

### 4.3 ③ 재배포 중 측정

| 시나리오 | 회차 | 멈춤 시간 | 걸린 예약의 실제 대기 | healthy까지 | 의뢰 생성 실패 |
| --- | --- | --- | --- | --- | --- |
| ③-r referral | 1 | 55.1 | 55.061 | 58 | 159건 |
| | 2 | **68.7** | 55.005 | 59 | 136건 |
| | 3 | 54.9 | 54.885 | 58 | 154건 |
| ③-s slot | 1 | 52.1 | 걸린 예약 없음 | 60 | 111건 |
| | 2 | 51.7 | 51.989 | 59 | 167건 |
| | 3 | 51.9 | 51.788 | 59 | 160건 |

- **걸린 예약**: 재시작 순간에 HOLD되어 서비스가 다시 뜰 때까지 기다린 예약입니다. 걸린 회차마다 1건이었습니다. 나머지 예약은 ①과 같은 0.2 ~ 0.5초였습니다.
- **healthy까지**: 재시작 명령부터 Docker 헬스체크 통과까지 걸린 시간입니다. 서비스는 대부분 이보다 약 3 ~ 7초 먼저 일을 다시 시작했습니다. Docker 헬스체크가 10초 간격이라 healthy 표시가 늦게 찍히기 때문입니다. ③-r 2회차만 healthy보다 약 10초 늦게 다시 HOLD가 생겼습니다. 남아 있던 요청이 없어 gateway가 새 referral을 찾은 뒤에야 새 의뢰가 들어왔기 때문입니다.
- **의뢰 생성 실패**: 본 측정 361건 중 `201 Created`를 받지 못한 요청 수입니다. 초당 2건이므로 실패 수 ÷ 2가 대략 의뢰를 못 만든 시간(초)입니다.
- 대부분 회차에서 멈춤 시간과 걸린 예약의 실제 대기는 0.3초 안으로 거의 같았습니다.
- ③-r 2회차만 멈춤 시간(68.7초)이 실제 대기(55.005초)보다 약 14초 길었습니다. gateway가 새 referral 인스턴스를 다시 찾는 시간까지 들어간 것으로 보입니다. 판단에는 큰 값을 써서 보수적으로 판단했습니다.

---

## 5. 발견 사항

### 5.1 한가할 때 HOLD 사용 시간은 거의 Outbox 발행 대기입니다

①(초당 2건)의 HOLD 사용 시간은 고르게 퍼지지 않고 두 값에 몰렸습니다.

| 값 | ① 결과 |
| --- | --- |
| 약 0.21초 | p50 0.209초. 절반 이상이 여기에 몰림 |
| 약 0.41초 | p95 0.406 ~ 0.415초. 느린 쪽은 여기에 몰림 |
| 그 사이 (0.3초 등) | 거의 없음 |

이유는 Outbox 발행 주기입니다. HOLD에서 확정까지 메시지는 Outbox를 두 번 거칩니다.

```
슬롯 HELD → [slot Outbox] SlotHeld 대기 → referral 처리 → [referral Outbox] BookSlot 대기 → 슬롯 BOOKED
```

- 각 Outbox의 발행 스케줄러는 0.2초마다 돕니다(`OUTBOX_PUBLISH_FIXED_DELAY_MS=200`).
- Kafka 전달과 DB 처리는 몇 ms밖에 걸리지 않습니다. 그래서 걸리는 시간은 거의 "발행을 몇 번 기다렸나"로 정해집니다.
- 대부분은 발행 시점이 잘 맞아 합쳐서 한 주기(약 0.2초)만 기다립니다 → **약 0.21초**
- 가끔 한 Outbox에서 발행을 간발의 차로 놓치면 다음 주기를 기다려 0.2초가 더 붙습니다 → **약 0.41초**

즉 한가할 때 HOLD 사용 시간은 처리 속도가 아니라 **Outbox 발행 주기**가 정합니다. 더 줄이려면 처리 속도가 아니라 발행 주기를 줄여야 합니다. 다만 0.2 ~ 0.4초는 5분(300초)의 0.2% 이하라서 HOLD 만료에는 영향이 없습니다.

### 5.2 재배포 때마다 거의 매번 1건이 재시작 시간만큼 기다립니다

- 재시작 6번 중 5번, 재시작 순간 HOLD된 예약 1건이 약 52 ~ 55초를 기다렸습니다.
- 원인은 종료 순서입니다. 두 서비스 모두 아래 순서로 멈춥니다. 코드와 Spring 소스로 확인했고 slot-service는 EC2 종료 로그로도 확인했습니다(5.2.1).
  1. **Outbox 발행 스케줄러**가 가장 먼저 멈춥니다. 종료 신호를 받자마자 멈추고 하던 일이 끝나길 기다리지 않습니다.
  2. **Kafka 리스너**가 멈춥니다. 이미 가져온 메시지 묶음은 끝까지 처리합니다.
  3. **웹 서버**(HTTP)가 멈춥니다.
  4. **Eureka 등록 해제**가 가장 마지막입니다.
- 그래서 스케줄러가 멈춘 뒤부터 리스너가 멈추기 전까지 처리된 메시지의 결과(`SlotHeld`, `BookSlot`)가 Outbox에 남습니다. 이 결과는 새 인스턴스가 떠서 발행할 때까지 기다립니다.

#### 5.2.1 종료 로그로 확인 (slot-service, 2026-12-17)

①과 같은 부하(초당 2건) 중에 slot-service를 재시작하면서 종료 로그를 저장했습니다. slot-service는 Outbox 발행과 메시지 수신을 `DEBUG` 로그로 남깁니다.

| 시각 | 로그 (핵심 부분) | 뜻 |
| --- | --- | --- |
| 03:33:03.174 | `Outbox 발행 완료 ... type=SlotBooked` | 옛 인스턴스의 **마지막 발행** |
| 03:33:03.447 | `slot-commands 수신. type=HoldRequested, key=...045e` | 마지막 HOLD 요청 처리. 슬롯이 HELD가 되고 `SlotHeld`가 Outbox에 저장됨 |
| 03:33:03.528 | `Unregistering application SLOT-SERVICE with eureka with status DOWN` | 종료 시작 |
| 03:33:03.874 | `slot-service: Consumer stopped` | **리스너는 여기서 멈춤** |
| 03:33:03.902 | `Commencing graceful shutdown` | 웹 서버 종료 |
| 03:33:06.968 | `DiscoveryClient : Unregistering ...` | Eureka 등록 해제 (마지막) |
| 03:33:56.593 | (새 인스턴스) `Outbox 발행 완료 ... type=SlotHeld` | 새 인스턴스의 첫 발행. 남아 있던 `SlotHeld`로 보임 |
| 03:33:57.058 | (새 인스턴스) `Outbox 발행 완료 ... type=SlotBooked` | 걸린 예약 확정. 약 53.6초 대기 |

- 스케줄러는 0.2초마다 돕니다. 살아 있었다면 03:33:03.57 무렵에 `...045e`의 `SlotHeld`를 보냈어야 합니다.
- 그런데 03:33:03.174 이후에는 발행 로그가 없습니다. 반면 리스너는 03:33:03.874까지 살아 있었습니다.
- 즉 종료가 시작된 직후 **스케줄러가 리스너보다 먼저 멈췄습니다.**
- 이 회차의 멈춤 시간은 53.3초, healthy까지는 61초였습니다(앞선 ③-s 51.7 ~ 52.1초와 비슷).
- referral-service는 같은 기본 설정이라 같은 순서로 멈출 것으로 보지만 종료 로그로는 확인하지 않았습니다. referral은 Outbox 발행 로그가 `DEBUG`로 켜져 있지 않습니다.

### 5.3 재배포 중에는 의뢰 생성이 약 1분 넘게 실패합니다

- referral-service는 의뢰를 만들 때 slot-service를 동기로 호출합니다. 그래서 slot-service만 재배포해도 의뢰 생성이 실패합니다.
- ③-s에서 slot은 약 52초 만에 돌아왔지만 의뢰 생성은 약 80초 동안 실패했습니다. referral이 Eureka에서 받은 slot 주소를 잠시 저장해 두고 쓰기 때문으로 보입니다(확인 필요).
- 이 문제는 HOLD 5분과는 별개입니다. 사용자 입장에서는 배포 때마다 1분 넘게 의뢰를 만들 수 없습니다.

---

## 6. 한계와 후속 과제

### 6.1 한계

- **처리량 한계를 넘는 부하가 오래 이어질 때는 측정하지 않았습니다.** 40건/초 1분 동안 최대 5.2초까지 늘었습니다. 몇 분 동안 이어지면 300초에 닿는지는 측정하지 않았습니다.
- **재배포 한 번만 반영했습니다.** 두 서비스를 동시에 배포하는 경우, Kafka 브로커 재시작, 긴 장애는 측정하지 않았습니다.
- **재배포는 `--force-recreate`로 흉내 냈습니다.** 실제 배포의 이미지 빌드 시간은 빠져 있습니다.
- **멈춤 시간은 낮은 부하(초당 2건)에서 쟀습니다.** 높은 부하에서 재배포하면 쌓인 메시지를 처리하느라 더 오래 걸릴 수 있습니다.

### 6.2 다시 검토해야 할 때

- 배포 방식이 바뀔 때 (무중단 배포, 인스턴스 여러 대)
- 컨슈머 설정(동시 처리 수, 세션 타임아웃)이 바뀔 때
- HOLD 뒤에 사람의 확인 단계가 생길 때. 이때는 5분이 사람을 기다리게 되므로 기준을 새로 정해야 합니다.

### 6.3 후속 과제

| 과제 | 내용 |
| --- | --- |
| 종료 순서 개선 | 스케줄러가 종료 때 남은 Outbox를 보내고 멈추게 하면 referral 재배포 때 남은 `BookSlot`의 대기는 줄일 수 있습니다. slot 재배포 때는 `BookSlot`을 slot 자신이 처리해야 하므로 대기가 남습니다. 이를 없애려면 무중단 배포가 필요합니다. |
| 재배포 중 의뢰 생성 실패 | 5.3의 원인 확인과 대응 |
| 장시간 고부하 | 처리량 한계를 넘는 부하가 몇 분 이어질 때 만료가 나는지 측정 |

---

## 7. 재현 방법

실제 측정에서 쓴 명령을 그대로 적었습니다. 터미널 두 개를 씁니다.

- **터미널 1**: 부하(k6)를 보내고 결과를 봅니다.
- **터미널 2**: ③에서 서비스를 재시작합니다.

### 7.1 준비

- 측정 규칙
  - EC2 배포 서버(`~/itda`)에서 측정합니다. k6도 서버 안에서 Docker로 실행합니다.
  - 시나리오마다 3회 반복합니다. 회차 사이에는 1분 쉽니다.
  - 회차를 시작하기 전에 `dc ps`로 모든 서비스가 `healthy`인지 확인합니다. ③ 직후에는 특히 확인합니다.
- 함수와 변수는 그 터미널에서만 유지됩니다. 새로 접속하면 다시 실행합니다.

**터미널 1: 변수와 함수**

```bash
cd ~/itda
alias dc='docker compose -f docker-compose.yml -f docker-compose.app.yml'
PGU=$(grep '^POSTGRES_USER=' .env | cut -d= -f2)
K6='docker run --rm -i --network host --user '"$(id -u):$(id -g)"' -v '"$PWD"'/load-test:/load-test grafana/k6 run -e TARGET=ec2 -e GATEWAY=http://localhost:8080'

reset_all() {
  docker exec -i itda-postgres psql -U "$PGU" -d referral_db -v ON_ERROR_STOP=1 < load-test/sql/reset-referral.sql > /dev/null \
    || { echo "referral 초기화 실패"; return 1; }
  out=$(docker exec -i itda-postgres psql -U "$PGU" -d slot_db -v ON_ERROR_STOP=1 < load-test/sql/reset-slot.sql) \
    || { echo "slot 초기화 실패"; echo "$out"; return 1; }
  if echo "$out" | grep -q 'AVAILABLE | 10000'; then
    echo "초기화 완료 (AVAILABLE 10000)"
  else
    echo "slot 초기화 결과 이상"; echo "$out"; return 1
  fi
}

wait_held() {
  while :; do
    n=$(docker exec -i itda-postgres psql -U "$PGU" -d slot_db -tA -c \
      "SELECT count(*) FROM p_slots WHERE equipment_id='f0000000-0000-0000-0000-00000000e001' AND status='HELD'")
    echo "$(date '+%H:%M:%S') still_held=$n"; [ "$n" = "0" ] && break; sleep 5
  done
}

score() {
  docker exec -i itda-postgres psql -U "$PGU" -d slot_db < load-test/sql/result-hold-usage.sql | tee "load-test/results/$1.txt"
}
```

| 이름 | 하는 일 |
| --- | --- |
| `dc` | 두 compose 파일을 함께 쓰는 `docker compose` 줄임말 |
| `K6` | 서버 안에서 k6를 Docker로 실행하는 명령 |
| `reset_all` | referral·slot 테스트 데이터를 초기화하고, 슬롯 10,000개가 `AVAILABLE`인지 확인 |
| `wait_held` | `HELD` 슬롯이 0이 될 때까지 5초마다 확인 |
| `score <파일명>` | `result-hold-usage.sql` 결과를 화면에 보여 주고 `load-test/results/<파일명>.txt`에 저장 |

**터미널 1: 비밀번호 입력**

```bash
read -s -p "부하 테스트 계정 비밀번호: " PW; echo
```

**터미널 1: 준비 확인**

```bash
type reset_all wait_held score > /dev/null && echo "함수 OK"; echo "PGU=[$PGU] PW=[${PW:+설정됨}] K6=[${K6:0:20}]"; dc ps
```

`함수 OK`, `PW=[설정됨]`이 나오고 모든 서비스가 `healthy`이면 준비가 끝난 것입니다.

**터미널 2: ③에서만 사용**

```bash
cd ~/itda
alias dc='docker compose -f docker-compose.yml -f docker-compose.app.yml'
restart_svc() {
  local svc=$1 ctr=itda-$1
  local t0=$(date +%s)
  echo "재시작 시작 $(date '+%H:%M:%S')"
  dc up -d --force-recreate "$svc"
  until [ "$(docker inspect -f '{{.State.Health.Status}}' "$ctr" 2>/dev/null)" = "healthy" ]; do sleep 1; done
  echo "healthy 완료 $(date '+%H:%M:%S') → $(( $(date +%s) - t0 ))초 걸림"
}
```

`restart_svc <서비스>`는 서비스를 새 컨테이너로 다시 띄우고 `healthy`까지 걸린 시간을 보여 줍니다.

### 7.2 측정

`<n>`은 회차 번호(1, 2, 3)로 바꿔서 실행합니다. 바꾸지 않고 실행하면 셸이 `<`를 입력 리다이렉션으로 읽어 에러가 납니다.

**① 낮은 부하 (터미널 1)**

```bash
reset_all && \
$K6 -e LOGIN_PASSWORD="$PW" -e RATE=2 -e DURATION=3m \
  --summary-export=/load-test/results/hold-fixed-<n>.json /load-test/k6/reservation-saga.js; \
wait_held && score hold-fixed-<n>
```

**② 단계적 증가 (터미널 1)**

```bash
reset_all && \
$K6 -e LOGIN_PASSWORD="$PW" -e MODE=ramp -e LEVELS=5,10,20,30,40 -e STEP=1m \
  --summary-export=/load-test/results/hold-ramp-<n>.json /load-test/k6/reservation-saga.js; \
wait_held && \
score hold-ramp-<n> && \
docker exec -i itda-postgres psql -U "$PGU" -d referral_db < load-test/sql/result-ramp.sql | tee load-test/results/hold-ramp-<n>-ramp.txt
```

`result-ramp.sql`(referral_db)은 의뢰 생성 → 확정 시간을 30초 구간별로 보여 줍니다. 부하 단계가 오르는데 확정 시간이 갑자기 늘어나는 구간이 처리량 한계입니다.

**③-r referral 재배포**

터미널 1

```bash
reset_all && \
$K6 -e LOGIN_PASSWORD="$PW" -e RATE=2 -e DURATION=3m \
  --summary-export=/load-test/results/hold-restart-r-<n>.json /load-test/k6/reservation-saga.js; \
wait_held && score hold-restart-r-<n>
```

터미널 2: 터미널 1의 k6 진행 표시가 `running (1m40s ...)` 근처일 때

```bash
restart_svc referral-service
```

**③-s slot 재배포**

터미널 1

```bash
reset_all && \
$K6 -e LOGIN_PASSWORD="$PW" -e RATE=2 -e DURATION=3m \
  --summary-export=/load-test/results/hold-restart-s-<n>.json /load-test/k6/reservation-saga.js; \
wait_held && score hold-restart-s-<n>
```

터미널 2: 터미널 1의 k6 진행 표시가 `running (1m40s ...)` 근처일 때

```bash
restart_svc slot-service
```

- ③에서는 재시작하는 동안 의뢰 생성이 실패해서, k6가 `thresholds ... have been crossed` 에러로 끝납니다. 이 시나리오에서는 정상입니다.

### 7.3 `result-hold-usage.sql` 쿼리

| 번호 | 내용 | 볼 값 |
| --- | --- | --- |
| 0 | 아직 `HELD`인 슬롯 수 | 0이 된 뒤 나머지를 봅니다 |
| 1 | 이력 사유별 건수 | `HOLD` 수 = `BOOK` 수, `HOLD_EXPIRED` 0 |
| 2 | 사용 시간 p50 / p95 / p99 / 최대, `headroom_s` | `headroom_s` = 300초 − 최대. 서비스가 이보다 오래 멈추면 만료 |
| 3 | 30초 구간별 사용 시간 | 부하에 따라 사용 시간이 어떻게 늘어나는지 |
| 4 | 만료된 HOLD 상세 | 1번에 `HOLD_EXPIRED`가 있을 때만 |
| 5 | HOLD가 가장 길게 끊긴 시간 (`stopped_s`) | ③의 멈춤 시간 |

- 부하 테스트 슬롯 날짜는 2027-01-04부터입니다(`reset-slot.sql`, `reservation-saga.js`). 이 날짜가 지나면 두 파일의 기준 날짜를 함께 옮겨야 합니다.
- k6 결과 요약 파일(`--summary-export`)에는 로그인 토큰이 들어가므로 공유하지 않습니다.
