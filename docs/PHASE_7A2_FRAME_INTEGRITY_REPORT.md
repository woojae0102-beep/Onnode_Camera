# PHASE 7-A.2 — Frame Provenance Integrity Audit & 7-B Readiness Gate

**작성일:** 2026-12-07  
**알고리즘 버전:** `phase7a2-frame-provenance-v1`  
**versionName:** `0.7.2-phase7a2` / **versionCode:** `3`

---

## 1. 저장소 및 Git 정보

| 항목 | 값 | 태그 |
|---|---|---|
| Root | `C:\Users\YHE\Desktop\OnNode_Dual_Platform_Depth_PoC` | `[FACT]` |
| remote | `https://github.com/woojae0102-beep/Onnode_Camera.git` | `[FACT]` |
| Branch | `main` | `[FACT]` |
| 작업 시작 HEAD | `888c1446e74f2c4602f5616457fd76445dad7c55` | `[FACT]` |
| 작업 종료 HEAD | `888c1446e74f2c4602f5616457fd76445dad7c55` (커밋 요청 없음; working tree에 7-A~7-A.2 변경) | `[FACT]` |
| 시작 시 version | `2` / `0.7.1-phase7a1` | `[FACT]` |
| 종료 시 version | `3` / `0.7.2-phase7a2` (코드 변경으로 증가) | `[FACT]` |
| PHASE 7-A.1 변경 | TimestampGate / MeasurementEngine snapshot / MainActivity stale 필터 존재 | `[FACT]` |

---

## 2. acquiredFromSameFrame의 실제 결정 방식

### 판정: **D (하드코딩) + C (호출자 전달) — A가 아님** `[FACT]`

| 위치 | 동작 |
|---|---|
| `MeasurementEngine.ingest` | `TimestampGate.check(..., acquiredFromSameFrame = true)` **항상 true** |
| `TimestampGate.check` 기본값 | **false** (fail-closed; 7-A.2에서 변경) |
| Frame identity 비교 | **없음** (객체 동일성 / timestamp 교차검증으로 sameFrame을 추론하지 않음) |

**요약:** 생산 경로는 “동일 Frame이다”를 **구조적 호출 계약으로 단언(assert)** 한다. TimestampGate는 Frame 객체를 보지 못하며, Boolean은 호출자가 넣는다. 변수명만으로 동일 Frame이 “검증”된 것은 아니다.

구조적으로는 **B에 가깝다**: 동일 `Session.update()` Frame이 DepthAcquisition → handleFrame → ingest → generateWorldFromFrame까지 전달된다. 다만 Gate 입장에서는 **A(독립 검증)가 아니라 C/D**이다.

---

## 3. Frame / Depth / Pose / Intrinsics 호출 경로

```text
ArCoreSessionManager.onDrawFrame
  val frame = session.update()                    // 단일 Frame F
  DepthAcquisition.acquire(frame)                 // F.camera tracking/pose snapshot
                                                  // F.acquireDepthImage16Bits()
                                                  // F.timestamp / depthImage.timestamp
  onFrame(result, frame)                          // 동일 F
MainActivity.handleFrame(result, frame)
  MeasurementEngine.ingest(frame, depthMmGrid, … timestamps from result)
    TimestampGate(..., acquiredFromSameFrame=true)  // 계약 단언
    DepthPointCloudGenerator.generateWorldFromFrame(frame, filtered)
      frame.camera.textureIntrinsics + frame.camera.pose
```

### Q1 — 동일 Frame 보장

| 데이터 | 출처 | 동일 Frame? | 태그 |
|---|---|---|---|
| Depth Image / grid | `frame.acquireDepthImage16Bits()` | F | `[FACT]` |
| Camera Pose (측정) | `generateWorldFromFrame` → `frame.camera.pose` | F | `[FACT]` |
| Intrinsics | `frame.camera.textureIntrinsics` → depth 해상도 스케일 | F | `[FACT]` |
| Frame Timestamp | `frame.timestamp` → stats → ingest | F | `[FACT]` |
| Tracking State | `frame.camera.trackingState` | F | `[FACT]` |
| stats.cameraPose | DepthAcquisition 시작 시 `frame.camera` (진단용; unproject에 미사용) | F | `[FACT]` |

실기기에서 Image.timestamp와 Frame.timestamp의 관측 skew: `[NOT VERIFIED]` / `[DEVICE]` 미실시.

### Q3 — Depth 획득 후 Frame 교체 경로

생산 경로에서 Depth 획득과 Pose/Intrinsics/ingest 사이에 `session.update()` 재호출 없음. `[FACT]`  
다른 Frame으로 교체되는 코드 경로 **없음** (단일 onDrawFrame 스코프의 `frame` val). `[FACT]`

---

## 4. 서로 다른 Frame의 데이터가 결합될 가능성

### 생산 경로

| 위험 | 결과 | 태그 |
|---|---|---|
| 이전 Frame Depth 캐시 후 다음 Frame Pose | MainActivity가 depth grid를 프레임 간 보관하지 않음 | `[FACT]` 결합 경로 없음 |
| 잘못된 ingest 호출 | `acquiredFromSameFrame=true` 하드코딩 → Gate가 교차 Frame을 막지 못함 | `[FACT]` API 남용 시 위험 |
| Timestamp만으로 교차 허용 (구정책) | **7-A.2에서 제거** | `[FACT]` |

### 결론

- **정상 앱 경로:** Depth + Pose + Intrinsics는 동일 Frame에서 구조적으로 결합. `[FACT]`
- **API 오용 경로:** 다른 Frame의 depth 배열을 ingest에 넘기면서 true를 단언하면 Gate는 속는다. `[FACT]`  
  → 완화: Gate 기본값 false + `acquiredFromSameFrame=false`면 skew와 무관 REJECT; 생산만 명시적 true.

---

## 5. TimestampGate 정책의 최종 판단

### 7-A.1 논리적 모순

- 원칙: 서로 다른 Frame의 Depth와 Pose를 조합하지 않는다.
- 구 테스트: **different Frame + skew ≤ 50ms → ACCEPT**

→ Gate가 “가까운 timestamp = 결합 허용”으로 동작하면 원칙과 모순. `[FACT]`

### 최종 정책 (7-A.2) `[FACT]`

| 조건 | Decision |
|---|---|
| timestamp ≤ 0 | REJECT_UNVERIFIABLE |
| acquiredFromSameFrame = **false** (임의의 skew) | **REJECT_CROSS_FRAME** |
| same Frame + skew ≤ 50ms | ACCEPT |
| same Frame + skew > 50ms | ACCEPT_SAME_FRAME_ALIGNED |

**`different Frame + skew ≤ 50ms`는 더 이상 ACCEPT가 아니다.**  
근거: timestamp 근접만으로 교차 Frame 결합을 허용하면 원칙 1을 위반한다. 동일 Frame 관계는 호출 구조(생산) 또는 명시적 단언으로만 인정한다.

`different Frame + skew ≤ 50ms`를 과거처럼 허용해야 할 근거: **없음** (폐지).

---

## 6. 변경한 소스 파일

| 파일 | 변경 |
|---|---|
| `measure/TimestampGate.kt` | 교차 Frame 무조건 REJECT; 기본값 false; REJECT_CROSS_FRAME |
| `measure/MeasurementEngine.kt` | same-Frame 계약 주석 |
| `ar/DepthAcquisition.kt` | provenance 주석 |
| `measure/DepthPointCloudGenerator.kt` | generateWorldFromFrame 계약 주석 |
| `measure/MeasurementConfig.kt` | ALGORITHM_VERSION |
| `app/build.gradle.kts` | versionCode 3 / `0.7.2-phase7a2` |
| `test/.../MeasurementReliabilityTest.kt` | 교차 Frame 테스트 수정 |
| `test/.../FrameProvenanceIntegrityTest.kt` | **신규** |

Dimension/Segmentation/READY/UI/iOS 미변경. `[FACT]`

---

## 7. 테스트 결과

| Suite | Tests | Fail | Error |
|---|---|---|---|
| MeasurementMathTest | 9 | 0 | 0 |
| MeasurementReliabilityTest | 32 | 0 | 0 |
| FrameProvenanceIntegrityTest | 10 | 0 | 0 |
| **합계** | **51** | **0** | **0** |

명령: `./gradlew :app:testDebugUnitTest` — **BUILD SUCCESSFUL** `[FACT]`

필수 케이스 커버: same-Frame 정상/50ms초과, cross-Frame 50ms이내·초과, provenance 미검증, 이전 Depth+다음 Pose 시뮬레이션, ts=0, 단위 오류, Session 변경 후 이전 READY 무효. `[FACT]`

---

## 8. APK 빌드 결과

| 항목 | 값 | 태그 |
|---|---|---|
| assembleDebug | SUCCESSFUL | `[FACT]` |
| 배포 경로 | `apk-output/OnNodeDepthPoC-PHASE7A2-debug.apk` | `[FACT]` |
| 크기 | 7,350,583 bytes | `[FACT]` |
| SHA-256 | `65BB9781705002C2778B53C1046DA3EB2000492CFD0409AED163B949D7602E62` | `[FACT]` |
| applicationId | `com.onnode.depthpoc` | `[FACT]` |
| versionCode / Name | `3` / `0.7.2-phase7a2` | `[FACT]` aapt |

---

## 9. 미해결 문제

| 항목 | 태그 |
|---|---|
| 실기기 Frame↔Depth timestamp skew 분포 | `[DEVICE]` / `[NOT VERIFIED]` |
| ingest 하드코딩 true를 Frame identity API로 자동 검증 | 불가에 가깝음; 구조 계약 + fail-closed Gate로 완화 `[FACT]` / 잔여 오용 위험 `[ASSUMPTION]` 낮음(단일 호출 경로) |
| 측정 정확도(실측 박스) | `[NOT VERIFIED]` |

---

## 10. PHASE 7-B 진행 가능 여부

| 조건 | 결과 |
|---|---|
| Depth·Pose 동일 Frame 구조적 보장 | **예** `[FACT]` |
| 교차 Frame 잘못된 조합 차단 | **예** (Gate REJECT_CROSS_FRAME + 생산 단일 경로) `[FACT]` |
| TimestampGate 논리 모순 해소 | **예** `[FACT]` |
| Session 변경 시 이전 데이터 무효 | **예** (7-A.1 유지) `[FACT]` |
| READY 게이트 유지 | **예** `[FACT]` |
| Unit Test 통과 | **51/51** `[FACT]` |
| APK 빌드 성공 | **예** `[FACT]` |

### 판정: **PHASE 7-B 진입 가능**

이번 작업에서 7-B UI 개발은 시작하지 않음. 대기.
