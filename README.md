# Hermod

[![License: Apache-2.0](https://img.shields.io/badge/license-Apache--2.0-blue.svg)](LICENSE)
![Kotlin](https://img.shields.io/badge/Kotlin-JDK_21-7F52FF?logo=kotlin&logoColor=white)
![Engines: Temporal | Conductor](https://img.shields.io/badge/engines-Temporal_%7C_Conductor-2088FF)
![Status: proof of concept](https://img.shields.io/badge/status-proof--of--concept-orange)

> Hermod는 **트랜잭션 OT/IT 연동**을 위한 **엔진 중립**, **계약 기반** 내구성 사가(durable-saga) 플랫폼이다. 각 단계의 복원력(resilience) 정책을 YAML 블록 계약에 한 번 선언하면 Temporal과 Conductor 양쪽에서 같은 계약을 실행한다. IIoT/DataOps 플랫폼(Ignition, Litmus, ThingWorx, NiFi)의 경쟁 제품이 아니라 보완 도구다.

![실패 시 완료된 작업이 역순으로 롤백되며 PLC는 작동하지 않는다](docs/demo/03-failsafe.gif)

*페일세이프(fail-safe) 실행(**Temporal**): 앞단 안전 사전 점검이 실패하고, 완료된 단계가 역순으로 롤백되며, 비가역 PLC 구동은 작동하지 않는다.*

![엔진 중립 데모 — Conductor에서 실행한 동일한 ot-recipe-apply: 같은 역순 보상, PLC 미작동, 전체 실행 재시도로 복구](docs/demo/05-engine-neutral.gif)

***Conductor**의 **같은 계약**: 같은 역순 보상, 마찬가지로 작동하지 않은 PLC, 전체 실행 재시도로 복구한다. 하나의 콘솔에서 양쪽 엔진을 모두 관찰한다.*

기존에 이 저장소에 있던 에피소드 외부 루프는 2026-10-05(커밋 `6e66dbe` 기준)에 [incident-recovery](https://github.com/picasso-robotics/incident-recovery)(구 koshchei)로 옮겼다. `incident-recovery` 저장소에는 로봇 셀의 단일 장애를 최초 증상부터 해결까지 추적하는 결정론적 상태 머신이 들어 있다. 이제 Hermod에는 사가 플랫폼만 남아 있다. 분리 이전의 커밋 이력은 이 저장소에 그대로 남아 있다.

이 프로젝트는 개념 증명(proof of concept)이다. 사가 데모는 단일 프로세스 로컬 데모(워커 하나, 단일 호스트의 Docker Compose 스택)다.

## 문제 배경

> **만든 이유.** Hermod는 작성자가 **Node-RED**로 만든 실제 공장 데이터 연동 플랫폼에서 출발했다. Node-RED 덕분에 운영자가 플로우를 직접 작성할 수 있었지만, 공장 전체의 연동을 단일 이벤트 루프에서 처리했고 플로우 중간에 부분 실패가 발생해도 깔끔하게 복구할 수 없었다. 완료된 쓰기를 되돌리지 못했고 재시작하면 진행 중이던 상태가 사라졌다. Hermod는 이 빈틈을 메우는, 내구성을 갖춘 계약 기반 해법이다.

공장 현장 연동은 원본 RDBMS에서 데이터를 읽고 OT 데이터와 조인·변환한 뒤 대상에 **트랜잭션으로** 쓰는 작업을 반복한다. 일부 단계는 **비가역**(PLC에 레시피를 쓰는 작업)이며, 이 플로우를 구성하는 사람은 **개발자가 아니라 운영자**다. 운영자는 보상(compensation)이나 멱등성(idempotency)을 이해하지 않으며, 이해할 필요도 없어야 한다.

기존 도구는 이 가운데 일부만 다룬다. 비주얼 플로우 도구(대표적으로 **Node-RED**)는 IoT 연동에서 운영자가 다루기 쉽지만 내구성 실행, 사가 보상, 멱등성, 크래시 복구 기능이 없다. IIoT 허브는 텔레메트리 컨텍스트를 제공하지만 단계 간 보상이 없다. 내구성 오케스트레이터(Temporal, Camunda)는 내구성 실행을 제공하지만 운영자 작성 기능과 OT 연결 기능이 없다. 남아 있는 공백은 **빈 교집합**이다. 가역 DB/파일 처리를 갖춘 단계 간 보상 사가를 운영자가 다루기 쉬운 작성 기능과 *함께* 제공하는 영역이다.

### 실제 현장의 문제다(꾸며낸 문제가 아니다)

시장 조사가 아니라 업계·커뮤니티·공식 문서의 근거로 솔직하게 정리한다.

- [Node-RED 공식 문서](https://nodered.org/docs/user-guide/context) — 플로우 컨텍스트는 **기본값이 인메모리이며 재시작 시 초기화된다**. → Hermod의 내구성 실행과 크래시 복구는 재시작 이후에도 실행 상태를 유지한다.
- [Steve's Node-RED Guide](https://stevesnoderedguide.com/node-red-event-loop-explained) — Node-RED는 **단일 스레드**로 동작한다. CPU 부하가 큰 노드가 **이벤트 루프를 차단해 모든 플로우를 멈추게 하므로**, "집중 처리가 필요한 애플리케이션에는 부적합하다". → Hermod는 단일 공유 루프 대신 워크플로우 엔진의 내구성 액티비티로 각 단계를 실행한다.
- [microservices.io (Chris Richardson)](https://microservices.io/patterns/data/saga.html) — 사가는 **수동으로 설계한 보상 트랜잭션**이 필요하며("ACID 트랜잭션의 자동 롤백 기능에 의존하는 대신"), **격리 부족에 따른 데이터 이상(anomalies)** 위험이 따른다. → Hermod는 보상을 직접 코딩하지 않고 각 블록 계약에서 역순 보상을 도출한다.
- [Plant Engineering](https://www.plantengineering.com/overcoming-it-ot-convergence-challenges-for-predictive-maintenance-in-process-manufacturing/) — 공정 제조 분야의 OT는 호환되지 않거나 노후한 프로토콜 위의 **"서로 다른 OT 시스템을 기워 붙인 구조"**이며, 연동은 **"시간과 비용이 많이 들고 복잡하다."** → Hermod는 이 연동을 트랜잭션으로 처리하는 엔진 중립 내구성 브리지다.

## 핵심 축 — 선언형 블록 계약

모든 블록에는 YAML 매니페스트 형태의 선언형 `BlockContract`가 함께 포함된다. 엔지니어는 블록당 한 번씩 멱등성 전략, 보상(가역성과 종류), 재시도 한도(retry budget), 사람 개입 정책(human policy)을 선언한다. 그러면 런타임이 모든 복원력 동작을 공통 방식으로 도출한다. 워크플로우별 오케스트레이션 코드는 작성하지 않는다. 엄격한 제어 규칙은 계약에 담기므로 플로우를 구성하는 운영자가 이를 신경 쓰지 않아도 된다.

기준 `actuate` 매니페스트에는 `reversibility: IRREVERSIBLE`, `human.requireApprovalBefore: true`, `retry.maxAttempts: 1`이 선언되어 있다. 운영자의 워크플로우에는 "PLC 전에 승인 대기" 같은 지시가 전혀 없지만, 계약에 그 규칙이 적혀 있고 양쪽 엔진이 이를 따른다. 전체 필드별 동작 매핑은 [`docs/architecture.md`](docs/architecture.md) §3에 정리되어 있다.

## 시나리오 — `ot-recipe-apply`

```
sensorRead (db.read) → recordPlan (db.upsert) → interlockAck (notify.email)
                     → preflight (transform.map) → applyPLC (actuate, IRREVERSIBLE + human gate)
```

- **정상 경로**: 모든 단계가 커밋되고 운영자가 게이트에서 승인하면 PLC가 한 번 작동한다.
- **실패**: 앞단 단계가 영구 실패해 실행이 `applyPLC`에 도달하지 못한다. 완료된 가역/완화 가능 단계는 **위상 정렬 역순(reverse-topological)**으로 보상하며, **비가역 PLC 구동은 작동하지 않는다**. (페일세이프 GIF, `03-failsafe.gif`.)
- **운영자 개입**: 비가역 단계 직전의 사람 승인 게이트에서 실행이 멈춘다. 운영자는 어느 엔진에서나 콘솔에서 승인, 거부, 재시도, 중단을 선택한다(`05-engine-neutral.gif`에서 Conductor의 전체 실행 재시도를 확인할 수 있다).

상세 해설: [`docs/scenario-ot-actuation-demo.md`](docs/scenario-ot-actuation-demo.md).

## 검증된 기능(+ 근거)

테스트 스위트는 `./gradlew test`로 12개 Gradle 모듈에서 **679개 테스트, 실패 0건**을 실행한다. 단위·통합 테스트 외에도 게이트 스크립트(`scripts/run-*-gate.sh`), E2E Playwright 하네스, 크래시 복구 하네스가 실제 프로세스의 동작을 검증한다. 표의 각 행에 이를 입증하는 게이트 스크립트, 테스트 또는 GIF 링크가 있다.

| 기능 | 근거 |
|---|---|
| **엔진 중립 컴파일 → 양쪽 엔진**: 단일 계약을 엔진 중립 IR로 컴파일한 뒤 Temporal과 Conductor용으로 변환(lower)한다(분기 병렬 동시성, 위상 정렬 역순 보상 포함). | [`run-compiler-ir-gate.sh`](scripts/run-compiler-ir-gate.sh), [`run-conductor-exec-gate.sh`](scripts/run-conductor-exec-gate.sh), [`run-conductor-concurrency-gate.sh`](scripts/run-conductor-concurrency-gate.sh), [`run-scenario-gate.sh`](scripts/run-scenario-gate.sh) |
| **사가 보상 타임라인**(양쪽 엔진): 완료된 작업을 위상 정렬 역순으로 최선(best-effort) 보상한다. | [`run-compensation-timeline-gate.sh`](scripts/run-compensation-timeline-gate.sh), [`run-conductor-comp-timeline-gate.sh`](scripts/run-conductor-comp-timeline-gate.sh) |
| **서드파티 플러그인**: jar로 배포한 플러그인 블록이 양쪽 엔진에서 실행된다. | [`run-add-block-gate.sh`](scripts/run-add-block-gate.sh), [`run-conductor-plugin-gate.sh`](scripts/run-conductor-plugin-gate.sh) |
| **크래시 복구**: `db.upsert` 도중 종료된 워커 작업을 Temporal이 새 워커에서 리플레이해 일관된 상태로 복구한다. | [`run-crash-recovery.sh`](scripts/run-crash-recovery.sh) |
| **멱등 수렴**: 중복 트리거가 단일 행으로 수렴한다. | [`IdempotencyConvergenceTest.kt`](runtime/src/test/kotlin/yggdrasil/hermod/runtime/IdempotencyConvergenceTest.kt) |
| **작성 UI + 운영자 Compose 캔버스**: 블록 레지스트리에서 생성한 팔레트, React Flow 캔버스. | [`run-authoring-gate.sh`](scripts/run-authoring-gate.sh), [`run-compose-run-gate.sh`](scripts/run-compose-run-gate.sh) |
| **F5 운영자 콘솔**: **양쪽** 엔진 모두의 실행 이력, 노드별 점등 표시, 보상 타임라인, 개입(재시도 / 중단 / 승인). | [`run-console-gate.sh`](scripts/run-console-gate.sh), [`run-conductor-console-gate.sh`](scripts/run-conductor-console-gate.sh), [`run-conductor-node-states-gate.sh`](scripts/run-conductor-node-states-gate.sh), [`run-conductor-retry-abort-gate.sh`](scripts/run-conductor-retry-abort-gate.sh), [`run-intervention-gate.sh`](scripts/run-intervention-gate.sh) |
| **Playwright E2E 데모 GIF**: 상단 GIF는 E2E 하네스로 생성했다. | [`run-e2e.sh`](scripts/run-e2e.sh) |
| **실행 인스턴스 장부(R01)**: 모든 실행과 재시도에는 `Idempotency-Key`가 필요하고 중복이 제거되며, 스트림당 활성 실행은 하나뿐이다. Conductor 재실행은 새 `executionInstanceId`를 받아 나중 시도가 이전 기록을 지우지 않으며, 보상 기록과 종료 거버넌스 이벤트는 실행 인스턴스별로 `governance_event` 장부에 저장되고 Sparkplug B 메트릭으로 발행된다. | [`r01-execution-instance.md`](docs/contracts/r01-execution-instance.md), [`run-outbound-emit-gate.sh`](scripts/run-outbound-emit-gate.sh) |
| **NCMD 명령 추적(R02)**: 각 NCMD 시도는 전송 전에 저장되어 `APPLIED`, `REFUSED`, `UNCONFIRMED` 중 하나로 확정되며, 기한 안에 응답이 없으면 `UNCONFIRMED`가 되어 보상이나 재시도 대신 단계를 보류(`HELD`)한다. 재실행은 재전송 전에 최근 시도를 확인하고, 게이트는 명령 대상과 주체별 Heimdall 승인·거부를 검증한다(Yggdrasil 항목 `E05`). | [`r02-command-tracking.md`](docs/contracts/r02-command-tracking.md), [`run-r2-ncmd-gate.sh`](scripts/run-r2-ncmd-gate.sh) |
| **거버넌스 이벤트 복구 API(H3)**: `NDATA`를 놓친 소비자는 한 스트림의 커밋된 거버넌스 이벤트를 위치 순으로 읽고, 이 API는 읽기 전용이라 `GET`이 워크플로를 시작하거나 장치를 호출하거나 MQTT를 전송하지 않는다. 인증은 스트림별 권한을 둔 SHA-256 저장 고정 베어러 토큰을 쓰며, 게이트는 트윈과 함께 서명 프로파일과 비서명 프로파일에서 복구와 재실행을 검증한다(Yggdrasil 항목 `E07`, `E08`). | [`h3-recovery-api.md`](docs/contracts/h3-recovery-api.md), [`run-outbound-emit-gate.sh`](scripts/run-outbound-emit-gate.sh) |
| **발행자 증명 기본 요구**: 컨트롤 플레인은 기본으로 Bifrost 발행자 증명을 요구하며, `HERMOD_REQUIRE_ATTESTATION`이 설정되지 않았거나 비어 있어도 요구한다. `false`, `off`, `0`만 이를 끌 수 있고, 그 밖의 값이 들어오면 기동에 실패한다. | [`CanonicalConfig.kt`](authoring-api/src/main/kotlin/yggdrasil/hermod/authoring/CanonicalConfig.kt) |

`:blocks` 모듈의 내장 핸들러 여섯 개는 `db.read`, `transform.map`, `db.upsert`, `notify.email`, `actuate`, `merge`다.

## 아키텍처 한눈에 보기

React 작성 UI는 블록 레지스트리에서 팔레트를 생성하며, 운영자는 이 팔레트로 워크플로우를 구성한다. `:authoring-api` 컨트롤 플레인은 이 정의를 엔진 중립 `WorkflowIR`로 한 번 **컴파일**하고, 각 백엔드가 단일 IR을 실제 엔진인 Temporal(`:runtime`) 또는 Conductor(`:compiler`)용으로 변환한다. 동일한 F5 콘솔에서 단일 `EnginePort` 경계(seam)로 양쪽 엔진의 실행을 관찰하며, 내구성 사가 상태는 Postgres에 저장된다.

```mermaid
flowchart LR
  C["Block contract<br/>(YAML)"] --> IR["WorkflowIR<br/>(engine-neutral)"]
  IR --> TB["TemporalBackend<br/>(:runtime)"]
  IR --> CB["ConductorBackend<br/>(:compiler)"]
  TB --> EP["EnginePort"]
  CB --> EP
  EP --> T["Temporal"]
  EP --> K["Conductor"]
  T --> F5["F5 console<br/>(observes both)"]
  K --> F5
```

12개 Gradle 모듈(`core`, `sdk`, `registry`, `blocks`, `dispatch`, `runtime`, `conductor-runtime`, `compiler`, `app`, `authoring-api`, `opcua`, `delegation`)과 React `authoring-ui`는 의존성 방향이 빌드에서 단방향으로 강제된다(전체 모듈 구성도, IR 파이프라인, 경계 불변식은 [`docs/architecture.md`](docs/architecture.md) 참고).

## 빌드 및 실행 / 직접 확인하기

사전 요구 사항: JDK(Gradle 툴체인이 foojay로 JDK 21을 자동 프로비저닝한다)와 **Docker**(Testcontainers / compose로 Postgres + Temporal + Conductor 실행).

```bash
# Unit + integration tests (Testcontainers spins up real Postgres/Temporal/Conductor)
./gradlew test                       # 548 tests, 0 failures

# Objective gate proof (real processes; needs the compose stack)
docker compose up -d                 # Postgres, Temporal, Conductor + UIs
bash scripts/init-db.sh              # apply schema
bash scripts/run-crash-recovery.sh   # kill worker mid-upsert; expect PASS, exit 0

# Regenerate the demo GIFs from the live app (Playwright E2E)
bash scripts/run-e2e.sh
```

### 빠른 시작 — 실행하고 콘솔 체험하기

로컬에서 앱을 띄우고 운영자 콘솔을 조작해 본다(오래 실행되는 명령은 각각 별도 터미널에서 실행한다).

1. **인프라 및 스키마 준비** — `docker compose up -d`(Postgres, Temporal, Conductor + UI)를 실행한 뒤 `bash scripts/init-db.sh`로 스키마를 적용한다.
2. **Temporal 워커 시작** — `./gradlew :app:run`(`yggdrasil.hermod.app.Worker` 진입점).
3. **컨트롤 플레인 시작** — `./gradlew :authoring-api:run`(**포트 18090**의 Spring Boot 엣지).
4. **UI 개발 서버 시작** — `authoring-ui/`에서 `npm install`(최초 1회) 후 `npm run dev` 실행(**포트 5173**의 Vite, `/api` → 18090 프록시).
5. http://localhost:5173 **열기** — **Compose** 탭에서 블록을 끌어다 워크플로우를 구성한 뒤, **Console** 탭에서 실행하며 노드별 점등 표시, 역순 보상, 운영자 개입(승인 / 거부 / 재시도 / 중단)을 실시간으로 확인한다.

> 솔직한 안내: 이 환경은 확장 배포나 프로덕션 배포가 아니라 **단일 프로세스 로컬 데모**(워커 하나, 단일 호스트의 compose 스택)다.

**직접 블록을 작성하거나 콘솔을 운영·설정하고 싶다면?** [**Hermod 사용 및 확장**](docs/usage.md) 개발자 가이드를 참고한다. 사용자 정의 블록 작성(스캐폴드 → 구현 → 배포 → 팔레트 → 구성 → 실행)과 운영·설정 방법을 다룬다.

## 솔직한 범위와 진행 방향

근거가 확보된 내용과 아직 가설인 내용을 명확히 기록해 둔다.

- **기술 내구성: 근거 확보.** **두 엔진 모두**(Temporal과 Conductor)의 실제 프로세스에서 내구성 사가, 멱등성(idempotency), 위상 정렬 역순 보상을 입증했으며, 운영자 콘솔도 두 엔진에서 모두 동작한다. 크래시 복구와 리플레이(replay)는 핵심 내구 엔진인 **Temporal에서만** 입증했다. [`docs/architecture.md`](docs/architecture.md) §8과 §10을 참고한다.
- **제품, UX, 수요: 가설.** 비개발자가 트랜잭션 사가를 작성하려 할지, 그리고 안전하게 작성할 수 있을지는 **검증되지 않았다**. 구매 의향도 검증되지 않았다. 상용화는 의도적으로 보류했다. 엔지니어링 산출물이며, 시장에서 검증된 제품이 아니다.

**완료.** 사가 플랫폼을 v0.1에서 v0.7까지 발전시켰고 엔진 중립 데모도 추가했다. 지원 기능은 [위의 표](#검증된-기능-근거)에 나와 있다.

**남은 후보 항목.** PLC 커넥터, 인증서 기반 OPC UA 보안, 타입 지정(`Double` 외) 쓰기, 현장 장비 대상 첫 실행(현재 OPC UA와 Sparkplug B 어댑터의 테스트와 게이트 스크립트는 Milo 시뮬레이터, 브로커, 랩 Ignition OPC UA 서버(`scripts/run-ignition-interop-gate.sh`)를 대상으로 하며, 실제 공장 설비에서는 실행하지 않았다), 게이트 스크립트용 상시 CI, 실제 운영자 대상 사용성 검증이 남아 있다.

## 문서

- [`docs/usage.md`](docs/usage.md) — **Hermod 사용 및 확장**: 실행, 블록 직접 작성, 콘솔 운영, 설정.
- [`docs/architecture.md`](docs/architecture.md) — 구현 기준 엔지니어링 심층 해설(핵심 축(keystone) 매핑, IR 파이프라인, 모듈 그래프, 검증, 솔직한 한계).
- [`docs/reference-architecture.md`](docs/reference-architecture.md) — 포트폴리오 전체 구성: hermod를 엣지 거버넌스 및 트윈/분석 프로젝트와 연동해 하나의 거버넌스 루프로 구성하는 방식.
- [`docs/scenario-ot-actuation-demo.md`](docs/scenario-ot-actuation-demo.md) — `ot-recipe-apply` 시나리오 단계별 심층 안내.
- [`docs/contracts/`](docs/contracts/) — **계약**: R01 실행 인스턴스, R02 명령 추적, H3 복구 API의 v1 계약 3건을 담는다. 다른 저장소는 SHA-256으로 고정한 사본을 보관한다.
- [incident-recovery](https://github.com/picasso-robotics/incident-recovery) (구 koshchei) — 에피소드 외부 루프(실행 방법, 설정). 2026-10-05에 incident-recovery 저장소로 옮겼다.

## 라이선스

**Apache License, Version 2.0** — [`LICENSE`](LICENSE)를 참고한다. Apache-2.0 조건에 따라 상업 및 비상업 이용을 모두 허용한다. OSI 승인을 받은 오픈소스 라이선스다(이전에는 PolyForm Noncommercial License 1.0.0을 적용했다).
