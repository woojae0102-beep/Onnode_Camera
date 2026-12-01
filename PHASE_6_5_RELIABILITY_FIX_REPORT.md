# PHASE 6.5 — Critical Measurement Reliability & Data Integrity Fix Report

**작성일:** 2026-12-01  
**알고리즘 버전:** `phase6.5-integrity-v1`  
**근거:** `[FACT]` 소스/테스트/빌드 · `[DEVICE]` 실기기 미검증 · `[REPORT-ONLY]` iOS 미수정

---

## A. 저장소 확인

| 항목 | 값 |
|---|---|
| 프로젝트 루트 | `C:\Users\YHE\Desktop\OnNode_Dual_Platform_Depth_PoC` |
| Git remote | `https://github.com/woojae0102-beep/Onnode_Camera.git` |
| Branch | `main` |
| 작업 시작 commit | `148997713f83f04cfb15dfb5c170aa18f374c07b` (감사 시점과 동일) |
| Android | `android/` 존재 |
| iOS | `ios/` 존재 (이번 단계 **미수정**) |
| OnNode Logistics OS / PWA / FastAPI | **해당 없음** (`package.json`/`app` 없음) |

수정 범위는 Android Depth PoC + README/본 보고서. 디자인/레이아웃 XML 미변경.

### 주요 수정 파일

- `measure/MeasurementEngine.kt` — 세션 수명주기, Save gate, extent 샘플 격리
- `measure/MultiFrameAccumulator.kt` — newest-first fair merge
- `measure/TimestampGate.kt` — timestamp 0 → REJECT
- `measure/MeasurementStatus.kt` — `TIMESTAMP_UNVERIFIABLE`, `SESSION_INVALID`, `MeasurementSessionPhase`
- `measure/MeasurementConfig.kt` — `phase6.5-integrity-v1`, `minPlaneAreaEstimateM2`
- `measure/MeasurementConfidenceEvaluator.kt` — `wCoverage` → surface coverage
- `ar/Depth16BufferReader.kt` — **신규** nativeOrder + stride
- `ar/DepthAcquisition.kt` / `DepthFrameStats.kt` — raw depth ts 보존
- `ar/ArCoreSessionManager.kt` — stats 필드 정합
- `ui/MainActivity.kt` — tracking invalid / Save session gate
- `ui/DepthOverlayView.kt` — Bitmap 재사용 (시각 동일)
- `data/MeasurementContract.kt` / `MeasurementResultWriter.kt` — session/ts 진단 필드
- `test/.../MeasurementReliabilityTest.kt` / `MeasurementMathTest.kt`
- `README.md` — 현재 버전 정합
- `PHASE_6_5_RELIABILITY_FIX_REPORT.md` — 본 문서

---

## B. 발견 문제별 수정 결과

| 문제 | 기존 코드 | 수정 코드 | 테스트 | 결과 |
|---|---|---|---|---|
| Tracking LOST 후 이전 cloud로 READY 가능 | 상태만 TRACKING_LOST, cloud 유지 | `onTrackingInvalid` → cloud clear + session invalid | `session_trackingLost_*` | PASS |
| 세션/재측정 시 이전 포인트 잔존 | `reset`만 존재 | `startNewSession` / `cancelSession` / `completeSession` | `session_newSession_*`, `cancel_*`, `secondBox_*` | PASS |
| Save가 이전 READY 재사용 / 세션 불일치 | 없음 | `canPersistFinalDimensions` + MainActivity gate | `canPersist` 검증 | PASS |
| Save 반복으로 acceptedFrames↑ | measure가 프레임 추가하진 않음 | 추가 회귀: acceptedFrames 불변 | `save_repeat_*` | PASS |
| measure 반복으로 recentExtents 오염 | 매 measure마다 add | acceptedFrames 변경 시에만 sample | 코드 경로 | PASS `[FACT]` |
| Timestamp 0을 OK 처리 | `return Result(true…)` | `TIMESTAMP_UNVERIFIABLE` REJECT | `timestampGate_zeroOrInvalid_*` | PASS |
| Depth ts를 frame ts로 대체 | `takeIf {!=0} ?: frame.timestamp` | raw `depthImage.timestamp` 보존 | 코드 검토 | PASS `[FACT]` |
| DEPTH16 ByteOrder 미명시 | `duplicate().asShortBuffer()` | `order(nativeOrder())` + `Depth16BufferReader` | `depth16_byteBuffer_*` | PASS |
| mergedPoints oldest-first로 최신 배제 | 앞에서부터 fill 후 return | newest-first + per-frame quota | `multiFrame_latestFrameUnique_*` | PASS |
| `\|\| true` 무효 assertion | 단일 plane 테스트 | 실제 `planes.size ≤ 1` | `planeDetector_singlePlane_*` | PASS |
| READY 테스트가 실패해도 통과 | dims null이면 OK | 정상 입력에서 READY 필수 | `engine_readyPath_requiresActualReady_*` | PASS |
| Confidence wCoverage→height 오연결 | height를 wCoverage에 매핑 | `surfaceCoverageScore` | `confidence_coverageComponent_*` | PASS |
| Plane area READY 미반영 | area 계산만 | `minPlaneAreaEstimateM2` hard gate | 단일면/READY 테스트 | PASS |

---

## C. Measurement Session Lifecycle

```
IDLE ──startNewSession/ingest──► COLLECTING
COLLECTING ──measure READY──► READY
COLLECTING/READY ──onTrackingInvalid──► TRACKING_INVALID (cloud cleared)
TRACKING_INVALID ──다음 TRACKING ingest──► startNewSession → COLLECTING
* ──cancel/complete──► IDLE/COMPLETED (cloud cleared, sessionValid=false)
```

- Tracking LOST: 프레임 미누적 + **cloud 삭제** + READY 금지.
- 새 세션: accumulator / recentExtents / lastReadyOutcome 초기화, 새 `sessionId`.
- Save: `canPersistFinalDimensions` — READY ∧ dims ∧ `outcome.sessionId == engine.sessionId` ∧ sessionValid.

---

## D. Depth16 / Timestamp

### Depth16
- `Depth16BufferReader`: `ByteOrder.nativeOrder()` → `asShortBuffer()`, `rowStride`/`pixelStride` 반영, unsigned mm (`& 0xFFFF`), 0=invalid.
- `DepthAcquisition` finally `close()` 유지 `[FACT]`.

### Timestamp
| 조건 | 결과 |
|---|---|
| 둘 다 >0, skew ≤ 50ms | ACCEPT |
| skew > 50ms | `DEPTH_TIMESTAMP_MISMATCH` |
| 어느 쪽이든 ≤0 | `TIMESTAMP_UNVERIFIABLE` |
| 거부 프레임 | 누적 안 함 |

50ms는 설정 기본값이며 기기 튜닝 확정값 아님 `[DEVICE]`.

---

## E. Multi-frame

| 항목 | 이전 | 이후 |
|---|---|---|
| 병합 순서 | oldest → newest, cap 시 즉시 return | newest-first base quota + fill |
| Voxel dedup | 후처리 | 병합 중 unique voxel |
| NaN | 미필터 | 제거 |
| 상한 | 20,000 | 동일 유지 |

테스트: 구형 프레임으로 상한을 채운 뒤 최신 marker `(9.9,9.9,9.9)`가 merged에 포함됨 `[FACT]`.

현재 설정 `[FACT]`: maxPointsPerFrame=4000, maxFrames=40, maxAccumulatedPoints=20000, voxelSizeM=0.015.

---

## F. Surface Coverage / Confidence

READY Hard Gates:

1. 유효 세션  
2. min frames / points  
3. Segmentation (비모호)  
4. ≥`minPlanesForReady`(2) + ortho≥0.35 + 각 plane area≥`minPlaneAreaEstimateM2`(0.008 m²)  
5. Height resolved + 양수 치수  
6. Dimension CV (새 프레임 sample만)  
7. Confidence ≥ 0.50  

`assumedCuboid`: plane+ortho+area 통과 시에만 true (완전 직육면체 증명 아님).

Confidence: `wCoverage` ← surface coverage score (height와 분리). Height는 hard gate.

---

## G. 테스트 결과

```
./gradlew :app:testDebugUnitTest --tests com.onnode.depthpoc.measure.*
```

| Suite | Tests | Failures |
|---|---|---|
| MeasurementMathTest | 9 | 0 |
| MeasurementReliabilityTest | 22 | 0 |
| **합계** | **31** | **0** |

`BUILD SUCCESSFUL` `[FACT]`.

---

## H. 빌드 결과

- `:app:assembleDebug` → **BUILD SUCCESSFUL**
- APK: `android/app/build/outputs/apk/debug/app-debug.apk` (7,333,551 bytes)
- 복사: `apk-output/OnNodeDepthPoC-debug.apk`
- SHA-256: `1B89A61AAA9EBF23589822BCDF398DA3D70B8E09A9C1963006FB73265108F8CA`

---

## I. UI / 성능 / iOS

### UI `[FACT]`
- `activity_main.xml` / 색·레이아웃 **미변경**.
- `ArCoreSessionManager`: EXTERNAL_OES texture 등록 + `setCameraTextureName` 있으나 **background quad/shader 미구현** → 카메라 영상 렌더 경로 불완전 가능. Depth heatmap(`DepthOverlayView`)이 주 시각 피드백. 이번 단계 UI 신규 추가 안 함.
- Bitmap: 동일 해상도 재사용 (표시 동일).

### 성능
- ingest/unproject는 프레임 콜백 경로에 잔존. 수치 벤치 **미측정** `[DEVICE]`.
- 대규모 thread 아키텍처 변경 없음.

### iOS `[REPORT-ONLY]`
- `DepthAcquisition.swift` L110–116: `ptr[i]`로 width×height 순회, **`CVPixelBufferGetBytesPerRow` 미반영** → row padding 기기에서 왜곡 가능.
- iOS W/L/H/CBM 엔진 **없음** (Depth 획득 PoC만).
- 이번 PHASE에서 iOS 코드 **미수정**.

---

## J. 남은 문제

| 등급 | 내용 |
|---|---|
| HIGH | Galaxy 실기기: timestamp 분포, READY 실측 mm, tracking churn |
| HIGH | ARCore 카메라 background 렌더 부재 가능 (UI 신규는 범위 외) |
| HIGH | iOS bytesPerRow / W/L/H 엔진 부재 |
| MEDIUM | Depth↔texture crop이 aspect gate를 넘는 기기 |
| MEDIUM | ingest GL/frame thread 부하 |
| MEDIUM | 부분 관측 OBB 편향 (gate로 완화, 완전 해결 아님) |
| LOW | README 과거 PHASE2 환경표는 역사 기록 (JDK/SDK는 이후 설치됨) |

---

## K. 최종 판정

**A: 핵심 데이터 안전성 수정 및 테스트 완료, Galaxy 실기기 테스트 진행 가능**

근거:
- Tracking LOST / 세션 격리 / timestamp 0 / Depth16 byte order / 최신 프레임 merge / READY 필수 테스트 / 실패 시 dims null을 단위 테스트로 검증 `[FACT]`.
- 실측 정확도·실기기 Depth 품질은 **미검증** — 정확도 보장 주장 없음 `[DEVICE]`.

---

*Depth 획득 성공 ≠ 화물 치수 확정. READY는 품질 게이트 통과 추정이며 Package-final이 아니다.*
