# PHASE 7-A — Android Camera Rendering & Dimension Engine Core Integration Report

**작성일:** 2026-12-07  
**알고리즘 버전:** `phase7a-core-integration-v1`  
**versionName:** `0.7.0-phase7a`

---

## 1. 저장소 및 Git 정보

| 항목 | 값 |
|---|---|
| 루트 | `C:\Users\YHE\Desktop\OnNode_Dual_Platform_Depth_PoC` |
| remote | `https://github.com/woojae0102-beep/Onnode_Camera.git` |
| branch | `main` |
| 작업 시작 HEAD | `888c1446e74f2c4602f5616457fd76445dad7c55` (PHASE 6.5) |
| 기준 언급 commit | `1489977…` — PHASE 6.5 시작점; 실제 작업 기준은 그 이후 `888c144` |
| applicationId | `com.onnode.depthpoc` |
| versionCode | `1` |
| versionName | `0.7.0-phase7a` |
| launcher | `.ui.MainActivity` |
| variant | `debug` |
| MeasurementEngine | 존재 `[FACT]` |

OnNode Logistics OS / PWA / FastAPI 아님. iOS 미수정.

---

## 2. PHASE 2 화면이 표시된 원인

### 추적 `[FACT]`

| 항목 | 결과 |
|---|---|
| 문구 선언 | `android/app/src/main/res/values/strings.xml` → `phase2_disclaimer` |
| 표시 | `activity_main.xml` → `txtDisclaimer` |
| launcher | `MainActivity` |
| MeasurementEngine 생성 | `MainActivity` 필드 — **있음** |
| ingest 호출 | `handleFrame` — **있음** |
| measure 호출 | Save 시에만 (기존) — **있음** |
| feature flag로 엔진 차단 | **없음** |

### 판정: **B + C (혼합, 핵심은 B)**

- **B:** 최신(6.5) 코드로 빌드돼도 UI 문구·Heatmap 중심 화면이 PHASE 2 검증 UX를 유지 → 사용자는 “L/W/H 계산 안 함”으로 인식.
- **C (부분):** Engine은 Frame `ingest` + Save `measure`에 연결돼 있었으나 (1) 카메라 Background **draw 없음**, (2) LIVE `measure` 주기 호출 없음, (3) READY 치수 UI 바인딩 없음 → “엔진이 안 도는 것처럼” 보임.
- **A 아님:** 소스가 구버전이어서가 아니라 **실행 UX/렌더 경로** 문제.

문구만 지우지 않고 `phase7_disclaimer`로 교체하고, 실제 렌더·주기 measure·상태/READY 표시를 연결함.

---

## 3. 실제 앱 실행 경로

```text
MainActivity
 → GLSurfaceView + ArCoreSessionManager.onDrawFrame
 → session.setCameraTextureName + session.update (단일 경로)
 → BackgroundRenderer.draw(frame)          [신규]
 → DepthAcquisition.acquire(frame)         [동일 Frame]
 → MainActivity.handleFrame
 → MeasurementEngine.ingest (TimestampGate + PointCloud)
 → (주기) worker: MeasurementEngine.measure
 → READY 시 txtStats에 W/L/H/CBM
 → Save: measure + canPersistFinalDimensions + MeasurementResultWriter
```

### 단계별 표 `[FACT]`

| 단계 | 구현 | 실제 호출 | 입력 | 출력 | 문제/비고 |
|---|---|---|---|---|---|
| Depth Acquisition | O | O | Frame | Depth16 grid | close() 유지 |
| Timestamp | O | O | frame/depth ts | Decision | same-Frame 정렬 수용 |
| Pose | O | O | Frame.camera.pose | World pts | 동일 Frame |
| Point Cloud | O | O | Depth+K+Pose | Points | 로그 hint |
| Segmentation | O | measure 시 | Points | Cluster | Save/주기 measure |
| Dimension Engine | O | measure 시 | Cluster | W/L/H | READY gate 유지 |
| CBM | O | READY dims | mm | cbm | 기존 계산 |
| UI | 부분 | O | Outcome | 상태/READY 문구 | 7-B에서 UX 완성 |

---

## 4. 수정 파일

| 파일 | 내용 |
|---|---|
| `ar/BackgroundRenderer.kt` | **신규** EXTERNAL_OES fullscreen quad |
| `ar/ArCoreSessionManager.kt` | Background draw + 단일 update |
| `ar/FrameDiagnostics.kt` | **신규** ≥30프레임 진단 링버퍼/Log |
| `measure/TimestampGate.kt` | same-Frame ALIGNED 수용 / 비동일 Frame은 REJECT |
| `measure/MeasurementEngine.kt` | ts decision 필드, lastLiveOutcome |
| `measure/MeasurementConfig.kt` | algo `phase7a-core-integration-v1` |
| `ui/MainActivity.kt` | 진단, 주기 measure, READY 표시 |
| `res/layout/activity_main.xml` | disclaimer 문자열, heatmap alpha 0.28 |
| `res/values/strings.xml` | `phase7_disclaimer` |
| `app/build.gradle.kts` | versionName 0.7.0-phase7a |
| `test/.../MeasurementReliabilityTest.kt` | same-Frame / mismatch 테스트 |

---

## 5. 카메라 렌더링 결과

| 항목 | 상태 |
|---|---|
| Texture EXTERNAL_OES | 생성 `[FACT]` |
| setCameraTextureName | 호출 `[FACT]` |
| samplerExternalOES + quad draw | **구현** `[FACT]` |
| transformDisplayUvCoords | 적용 `[FACT]` |
| session.update 단일 경로 | 적용 `[FACT]` |
| Galaxy에서 영상 육안 확인 | **`[DEVICE TEST REQUIRED]` / `[NOT VERIFIED]`** |

Heatmap alpha 0.65→0.28로 카메라가 가려지지 않게 조정 (색상/레이아웃 구조 유지).

---

## 6. Timestamp 원인 및 수정 결과

### 원인 분석 `[FACT]`

- 실기기에서 `DEPTH_TIMESTAMP_MISMATCH` 관찰 (사용자 보고).
- ARCore `DepthMode.AUTOMATIC` + `Frame.acquireDepthImage16Bits()`는 **해당 Frame에 정렬된 Depth**를 제공. Depth `Image.timestamp`는 추정/재투영 시각이라 Frame.timestamp와 수십~수백 ms 어긋날 수 있음.
- 기존 50ms hard reject는 **동일 Frame 획득 경로**에서 정상 Depth까지 차단할 수 있음.

### 수정 (금지사항 준수)

- Gate 비활성화 / ts 덮어쓰기 / 무조건 OK **하지 않음**.
- `timestamp ≤ 0` → 계속 `TIMESTAMP_UNVERIFIABLE` REJECT.
- skew ≤ 50ms → ACCEPT.
- skew > 50ms **이고** `acquiredFromSameFrame=true` → `ACCEPT_SAME_FRAME_ALIGNED` (로그에 skew·사유 기록).
- skew > 50ms **이고** same-Frame 아님 → `DEPTH_TIMESTAMP_MISMATCH` REJECT.

### 진단

`FrameDiagnostics` Logcat 태그 `OnNodeDepthDiag` — 링버퍼 48개 (≥30).

---

## 7. Pose / Intrinsics 연결 결과

- Depth / Pose / Intrinsics / Tracking / Frame ts: **동일 Frame**에서 획득 `[FACT]`.
- Intrinsics: textureIntrinsics → depth WxH 스케일 + aspect gate (기존 6.5) 유지.
- 160×90용 임의 Intrinsics 생성 **없음**.
- 실기기 fx/fy/cx/cy 덤프: Debug 로그에 엔진/진단 경로 존재; Galaxy 실측값 기록은 **`[DEVICE TEST REQUIRED]`**.

---

## 8. Point Cloud 생성 결과

- `DepthPointCloudGenerator.generateWorldFromFrame` → ingest → accumulator `[FACT]`.
- UI/로그: `lastIngestPointCount`, `acceptedFrames`.
- NaN 필터: accumulator 유지.
- 실기기 포인트 수 분포: **`[NOT VERIFIED]`**.

---

## 9. Dimension Engine 실제 호출 결과

| 호출 | 경로 |
|---|---|
| ingest | 매 Depth 프레임 (TRACKING) |
| measure | 누적 ≥ minFrames 후 약 8프레임마다 worker + Save |
| Segmentation/Plane/OBB/CBM | measure() 내부 |
| READY dims UI | `MEASUREMENT_READY`일 때만 txtStats |
| canPersistFinalDimensions | Save 유지 |

고정 W/L/H 삽입 **없음**. READY 조건 완화 **없음**.

---

## 10. W/L/H 및 CBM 연결 결과

- 내부 mm / CBM = 기존 `BoxDimensionCalculator` `[FACT]`.
- READY일 때만 숫자 표시 `[FACT]`.
- Galaxy 실측 오차: **`[DEVICE TEST REQUIRED]`**.

---

## 11. 테스트 결과

```
./gradlew :app:testDebugUnitTest --tests com.onnode.depthpoc.measure.*
```

| Suite | Tests | Failures |
|---|---|---|
| MeasurementMathTest | 9 | 0 |
| MeasurementReliabilityTest | 23 | 0 |
| **합계** | **32** | **0** |

신규: same-Frame large skew ACCEPT / non-same-Frame REJECT.

`assembleDebug`: 빌드 확인 대상 (보고서 작성 시점 실행).

---

## 12. 미해결 항목

| 등급 | 항목 |
|---|---|
| HIGH | Galaxy 카메라 영상 육안 확인 `[DEVICE]` |
| HIGH | 실박스 READY → W/L/H/CBM 실측 `[DEVICE]` |
| MEDIUM | 일반 사용자 UX(안내/초기화/Debug 분리) → **PHASE 7-B** |
| MEDIUM | ingest가 GL/frame 콜백에서 무거움 — 성능 실측 후 분리 검토 |
| LOW | versionCode 여전히 1 |

---

## 13. 2차 작업(PHASE 7-B)에 필요한 정보

1. 본 빌드 APK로 Galaxy에서 Logcat `OnNodeDepthDiag` / `MainActivity` / `BackgroundRenderer` 확인.
2. 카메라 검은 화면 여부 → GL 오류 로그 있으면 공유.
3. `timestampDecision=ACCEPT_SAME_FRAME_ALIGNED` 빈도.
4. `acceptedFrames` 증가 여부 및 READY 도달 여부.
5. 줄자 실측 박스 3종 기록 양식 (7-B).
6. 사용자 안내 문구·초기화 버튼·Debug 패널은 7-B에서 기존 레이아웃 유지하며 확장.

---

## 최종 질문에 대한 답 (코드 연결 vs 실기기)

**"현재 Galaxy 앱에서 실제 카메라 영상을 보면서 … W/L/H와 CBM을 계산하는가?"**

| 구분 | 답 |
|---|---|
| 코드 경로 연결 | **예** — 동일 Frame → Depth → ingest → 주기 measure → READY 시 UI 표시 `[FACT]` |
| 카메라 draw 코드 | **구현됨** `[FACT]` |
| Galaxy 육안/실측 성공 | **아직 아님** `[NOT VERIFIED]` / `[DEVICE TEST REQUIRED]` |

이번 단계(7-A)는 핵심 엔진·카메라 렌더 경로 연결까지. 일반 UX 완성·최종 APK 배포 전달은 7-B.
