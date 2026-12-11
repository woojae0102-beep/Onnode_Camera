# PHASE 8-B.1 — RGB-D Fusion Integration Audit, Coordinate Validation & Reliability Hardening Report

- **프로젝트:** OnNode Dual Platform Depth PoC (`C:\Users\YHE\Desktop\OnNode_Dual_Platform_Depth_PoC`) `[FACT]`
- **Git 기준:** Branch `main`, HEAD `888c1446e74f2c4602f5616457fd76445dad7c55` (working tree에 PHASE 7-A ~ 8-B.1 변경 보유, 미커밋) `[FACT]`
- **이전 기준:** PHASE 8-B (`versionCode = 7`, `versionName = "0.9.2-phase8b"`, `applicationId = com.onnode.depthpoc`) `[FACT]`
- **현재 기준:** PHASE 8-B.1 (`versionCode = 8`, `versionName = "0.9.3-phase8b1"`, `applicationId = com.onnode.depthpoc`) `[FACT]`
- **기존 보호 파일 무변경 확인:** `MeasurementEngine.kt`, `TimestampGate.kt`, `DepthAcquisition.kt`, `ArCoreSessionManager.kt`, `BackgroundRenderer.kt`, `PlaneDetector.kt`, `BoxGeometryEstimator.kt`, `BoxDimensionCalculator.kt`, `MeasurementConfidenceEvaluator.kt`, `MeasurementResultWriter.kt`, `MeasurementContract.kt`, `activity_main.xml`, `strings.xml` — PHASE 8-B.1에서 **0줄 수정** `[FACT]`

---

## 1. 기존 PHASE 8-B 구현 검토 (정밀 감사 결과)

PHASE 8-B 코드 전체를 감사한 결과 다음 7가지 실제 결함·취약점을 식별하고 PHASE 8-B.1에서 최소 범위로 수정했다. `[FACT]`

| # | 대상 파일 | 발견된 결함 / 취약점 | 심각도 | PHASE 8-B.1 조치 |
|---:|---|---|---|---|
| 1 | `RgbdGeometryEstimator.kt` | `if (depthIntrinsics.scaledToDepthImage) depthIntrinsics else depthIntrinsics` — **미스케일 Depth Intrinsics 스케일링이 no-op 버그** | 높음 | `resolveDepthIntrinsics()` 구현: aspect ratio 검증 후 `(depthWidth, depthHeight)`로 실제 스케일링, 불일치 시 `INVALID_DEPTH` 거부 `[FACT]` |
| 2 | `RgbdGeometryEstimator.kt` | 단일 프레임 RGB-D 추정에서 `accumulatedFrameCount` 기본값이 `MeasurementConfig.minFramesForMeasurement`(=5)로 하드코딩되어 **신뢰도(`wMultiFrame`)가 부풀려짐** | 높음 | 기본값을 `1`로 수정하여 단일 프레임 신뢰도를 정직하게 반영 `[FACT]` |
| 3 | `RgbdFrameSynchronizer.kt` | `depthFrameDiff = abs(frameTs - depthTs)`를 계산만 하고 **threshold 검사가 누락**됨; 또한 `activeSessionId`, `frameSequence` 단조 증가, 오래된 프레임(`STALE_FRAME`) 거부 부재 | 높음 | `DEPTH_FRAME_SKEW_EXCEEDED`, `FRAME_SEQUENCE_INVALID`, `STALE_FRAME`, `activeSessionId` 검사 추가 `[FACT]` |
| 4 | `RgbdCoordinateMapper.kt` & `MainActivity.kt` | `MainActivity`가 `arCoreMappedDepthCorners = null`만 전달하여 **ARCore 2D Transform 경로가 실런타임에서 dead path**였고, 두 경로 비교(`mappingDifferencePixels`) 및 `DEVICE_UNVERIFIED` 상태가 없었음; `undoRgbTransform`이 `scale <= 0`을 `coerceAtLeast(1e-4f)`로 왜곡 | 높음 | GL 스레드에서 `captureArCoreTransformSample(frame, w, h)` 캡처 → 오프-스레드 아핀 적용 + 4번째 모서리 선형성 잔차 검증 + Pinhole Intrinsics와의 `mappingDifferencePixels` 비교 진단 + `DEVICE_UNVERIFIED` 명시 + `INVALID_TRANSFORM` 거부 `[FACT]` |
| 5 | `RgbdDepthSampler.kt` | `outerRingInner/Outer`, `250mm/120mm/220mm`, `MAD floor/multiplier`가 코드에 하드코딩됨; 외부 링이 경계에서 잘릴 때 내부 이봉(bimodal) 배경 혼입 미감지; 전체 무효 Depth(`INVALID_DEPTH`) 미구분 | 중간 | 모든 임계값을 `SamplingParams` 설정값으로 분리; `INVALID_DEPTH` 구분; `detectBimodalDepthGap`으로 경계 ROI의 이봉 배경 혼입 감지 `[FACT]` |
| 6 | `RgbdMeasurementAdapter.kt` & `MainActivity.kt` | 실패 시 기존 Depth 엔진을 **실제로 호출하는 provider 경로가 없고** 캐시된 `lastDisplayedOutcome`을 세션 검증 없이 전달하여 Reset 직후 stale READY 누출 위험 존재 | 높음 | `depthFallbackProvider: (() -> MeasurementOutcome?)?` 도입 및 `depthFallbackInvoked` 추적 + RGB/Packet/Depth 3곳 모두 `activeSessionId` 일치 및 `STALE_SESSION` 차단 강제 `[FACT]` |
| 7 | `RgbdFusionModels.kt` | `READY == true` 시 W/L/H > 0 및 CBM 계산 일치성 불변식 미검증; `GeometryEstimationStatus`에 `GEOMETRY_READY`, `INVALID_DEPTH`, `BACKGROUND_CONTAMINATED` 미분리 | 중간 | `RgbdFusionResult.init`에 READY 양수 치수·CBM 일치(`<= 1e-5`) 불변식 추가; 상태 enum 및 `SurfaceObservationType` 완비 `[FACT]` |

---

## 2. 좌표 변환의 기술적 근거 (`RgbdCoordinateMapper.kt`)

### A. ARCore `Frame.transformCoordinates2d` 경로
- **API 입력/출력:** `Coordinates2d.IMAGE_PIXELS` (CPU 카메라 이미지 `acquireCameraImage()`의 top-left 원점 픽셀 `(u, v)`) → `Coordinates2d.TEXTURE_NORMALIZED` (GPU 카메라 텍스처 정규화 좌표 `[0,1]×[0,1]`). `[FACT]`
- **오프-스레드 연결 구조 (PHASE 8-B.1 신규):** GL 스레드에서 `Frame`이 유효한 시점에 이미지 4모서리 `(0,0), (W,0), (0,H), (W,H)`를 `captureArCoreTransformSample()`로 변환해 `ArCoreTransformSample`로 보존한다. Worker가 RGB 4꼭짓점을 검출한 뒤 이 아핀 변환을 적용하며, 4번째 모서리 예측 잔차(`arcoreLinearityResidualPx`)가 `1.5px`를 초과하면 `NONLINEAR_TRANSFORM_RESIDUAL`로 거부한다. `[FACT]`
- **미검증 전제:** `TEXTURE_NORMALIZED`에 `(depthWidth, depthHeight)`를 곱하는 것은 ARCore `Depth16` 이미지가 GPU 텍스처와 동일한 FOV/원점/축 방향을 공유한다는 ARCore Depth 가이드에 근거하나, **디바이스별 미세 crop/offset 또는 Y축 반전 여부는 실기기 검증 전까지 확정할 수 없다.** `[DEVICE REQUIRED]` `[UNKNOWN]`

### B. Pinhole Intrinsics 광선 투영 경로
- **수식:**
  - `Camera.imageIntrinsics` ($K_{\text{rgb}}$)와 `Camera.textureIntrinsics` ($K_{\text{depth}}$)를 각각 실제 `(rgbWidth, rgbHeight)`와 `(depthWidth, depthHeight)`로 aspect ratio 검증(`<= 8%`) 후 스케일링한다. `[FACT]`
  - `undoRgbTransform()`으로 회전(0/90/180/270)·crop·scale을 원복(비정상 scale/crop은 `INVALID_TRANSFORM` 거부)한 뒤:
    \[
    x_n = \frac{u_{\text{rgb}} - c_{x,\text{rgb}}}{f_{x,\text{rgb}}},\quad
    y_n = \frac{v_{\text{rgb}} - c_{y,\text{rgb}}}{f_{y,\text{rgb}}},\quad
    u_{\text{depth}} = x_n f_{x,\text{depth}} + c_{x,\text{depth}},\quad
    v_{\text{depth}} = y_n f_{y,\text{depth}} + c_{y,\text{depth}}
    \]
  - ARCore 카메라 로컬 좌표계(`X=(u-cx)*d/fx`, `Y=(cy-v)*d/fy`, `Z=-d`)에서 두 수식은 동일한 정규화 광선 방향 `(xn, -yn, -1)`을 수학적으로 보존한다. `[FACT]`
- **미검증 전제:** CPU 이미지 스트림과 Depth/Texture 스트림이 **동일 광학 중심**을 공유하고 **렌즈 왜곡 차이 및 센서 crop 오프셋**이 무시 가능하다는 전제는 Galaxy 실기기에서 직접 검증해야 한다. `[DEVICE REQUIRED]`

### C. 두 경로 비교 진단 구조
- `CoordinateMappingComparison`에 `rgbCornerCoordinates`, `arcoreMappedCoordinates`, `intrinsicsMappedCoordinates`, `mappingDifferencePixels`(평균 px), `maxMappingDifferencePixels`(최대 px), `arcoreLinearityResidualPx`, `verificationState`, `mappingFailureReason`을 기록한다. `[FACT]`
- 두 경로의 평균·최대 픽셀 차이를 실기기에서 측정하기 전까지 `verificationState`는 항상 **`DEVICE_UNVERIFIED`**를 유지한다. `[FACT]`
- `requireDeviceVerification = true` 호출 시 `CoordinateMappingStatus.DEVICE_UNVERIFIED`로 거부되며, **실기기 검증 없이 임의의 픽셀 오차 허용치를 정해 실측 정확도 성공으로 판정하지 않는다.** `[FACT]`

---

## 3. 실제 정합 검증 여부

- **합성 데이터 검증:** 640×480 ↔ 160×120, 1280×720 ↔ 160×90, 90°/270° 회전, crop/scale, 경계 초과, aspect mismatch, ARCore 아핀 샘플 vs Intrinsics 비교(`2.0px` 차이 측정) 단위 테스트 통과. `[TEST PASS]`
- **실기기(Galaxy) 정합 검증:** `adb devices -l` 확인 결과 연결된 실기기 없음 → **`DEVICE_UNVERIFIED`** 상태 유지. `[DEVICE REQUIRED]`
- **UI/최종 치수 보호:** `MainActivity`는 실기기 검증 전까지 `RgbdFusionResult`를 진단 패널(`txtCornerDebug`)과 JSON `rgbd_fusion_metadata`에만 기록하며, 사용자 최종 치수(`txtDims`) 및 저장 치수(`width_mm/length_mm/height_mm/cbm`)는 기존 `MeasurementEngine` 결과를 덮어쓰지 않는다. `[FACT]`

---

## 4. Frame Synchronization 검토 (`RgbdFrameSynchronizer.kt`)

| 검증 항목 | 구현 상태 | 거부 상태 코드 | 태그 |
|---|---|---|---|
| `sessionId == rgbSessionId == depthSessionId == activeSessionId` (>0) | 구현·테스트 완료 | `SESSION_MISMATCH` | `[FACT]` `[TEST PASS]` |
| `frameSequence > 0` 및 단조 증가(`> lastAcceptedFrameSequence`) | 구현·테스트 완료 | `FRAME_SEQUENCE_INVALID` / `STALE_FRAME` | `[FACT]` `[TEST PASS]` |
| `rgbFrameId == depthFrameId` (>0, 동일 ARCore `Frame`) | 구현·테스트 완료 | `FRAME_ID_MISMATCH` | `[FACT]` `[TEST PASS]` |
| `frameTimestampNs`, `rgbImageTimestampNs`, `depthImageTimestampNs` > 0 | 구현·테스트 완료 | `TIMESTAMP_UNVERIFIABLE` | `[FACT]` `[TEST PASS]` |
| 오래된 프레임 거부 (`latestFrameTs - frameTs > 500ms`) | 구현·테스트 완료 | `STALE_FRAME` | `[FACT]` `[TEST PASS]` |
| `|rgbTs - depthTs| <= maxRgbDepthSkewNs` (50ms) | 구현·테스트 완료 | `TIMESTAMP_MISMATCH` | `[FACT]` `[TEST PASS]` |
| `|frameTs - rgbTs| <= maxRgbFrameSkewNs` (50ms) | 구현·테스트 완료 | `TIMESTAMP_MISMATCH` | `[FACT]` `[TEST PASS]` |
| `|frameTs - depthTs| <= maxDepthFrameSkewNs` (50ms, **PHASE 8-B 누락 수정**) | 구현·테스트 완료 | `DEPTH_FRAME_SKEW_EXCEEDED` | `[FACT]` `[TEST PASS]` |
| Reset / Tracking LOST 시 Worker·Sequence 무효화 | `MainActivity` & `CornerDetectionWorker` 연동 완료 | `SESSION_MISMATCH` | `[FACT]` `[TEST PASS]` |
| 실기기 실제 timestamp skew 분포 | 미측정 (`temporalSyncOnly = true`로 공간 정합과 명시 분리) | — | `[UNKNOWN]` `[DEVICE REQUIRED]` |

> **명시적 구분:** 동일 ARCore `Frame`에서 RGB와 Depth를 획득했다는 사실(`SYNCHRONIZED_SAME_FRAME`)은 **프레임 출처 일관성**을 뜻하며, 카메라 센서와 Depth 추정 파이프라인의 **물리적 노출 시점 완전 일치**나 **공간 픽셀 정합**을 보장하지 않는다. `[FACT]`

---

## 5. Depth Sampling 분석 (`RgbdDepthSampler.kt`)

### 설정값 분리 (`SamplingParams`) 및 근거
| 파라미터 | 기본값 | 근거 / 검증 상태 |
|---|---|---|
| `innerShrinkFactor` | `0.08f` (8%) | 경계 Depth bleed 완화용 합성 기본값 — 소형 박스/원거리에서 과도 축소 가능 `[DEVICE REQUIRED]` |
| `outerRingInnerScale` / `outerRingOuterScale` | `1.12f` / `1.28f` | 박스 외곽 바닥·배경 참조 링 합성 기본값 `[DEVICE REQUIRED]` |
| `minOuterRingSamples` | `16` | 외부 링 중앙값 신뢰 최소 샘플 수 `[DEVICE REQUIRED]` |
| `backgroundSeparationMm` / `backgroundMatchToleranceMm` / `foregroundGapMinMm` | `250` / `120` / `220` mm | 전경 박스 vs 배경 분리 휴리스틱 `[DEVICE REQUIRED]` |
| `maxBackgroundBleedRatio` | `0.35f` | ROI 내 배경 혼입 상한 `[DEVICE REQUIRED]` |
| `bimodalGapMm` / `maxBimodalSecondaryRatio` | `350` mm / `0.30f` | 외부 링이 화면 경계에 잘린 경우 ROI 내부 단절 이봉 분포(배경/타 물체) 감지용 `[FACT]` `[DEVICE REQUIRED]` |
| `madThresholdFloorMm` / `madScaleMultiplier` | `60` mm / `3.0f` | Median+MAD 이상치 제거 (저노이즈 평면 과기각 방지 floor 포함) `[FACT]` `[DEVICE REQUIRED]` |
| `minValidPixels` / `minValidRatio` / `maxOutlierRatio` | `40` / `0.30f` / `0.45f` | 데이터 부족·고노이즈 차단 `[FACT]` `[DEVICE REQUIRED]` |

### 핵심 질문 6항목 검증
1. **내부 영역이 박스 표면만 포함하는가?** 8% 축소로 가장자리 혼입을 줄이나, RGB 사각형이 박스 윤곽을 과대 검출하면 배경이 들어올 수 있음 → 외부 링 비교 + 이봉 갭 감지로 이중 방어. `[FACT]` `[DEVICE REQUIRED]`
2. **배경 Depth 혼입 감지:** 외부 링 비교(`t10` 기존)와 외부 링 부재 시 이봉 갭 감지(`t10` 신규) 모두 `BACKGROUND_CONTAMINATED`로 차단 확인. `[TEST PASS]`
3. **모서리·가림 왜곡:** 가림으로 무효 Depth가 늘면 `INVALID_DEPTH` / `INSUFFICIENT_DEPTH_PIXELS`, 스파이크 노이즈는 Median+MAD로 제거 및 `HIGH_OUTLIER_RATIO` 차단. `[TEST PASS]`
4. **단일 평면 구분:** Depth Sampling은 ROI 내 유효 표면 추출을 담당하며, 단일 평면 3D 거부 책임은 `RgbdGeometryEstimator`에서 `SINGLE_PLANE` → `INSUFFICIENT_GEOMETRY`로 차단. `[TEST PASS]`
5. **Depth 데이터 부족 시 안전 실패:** 전체 0/범위 밖 → `INVALID_DEPTH`, 소수 유효 픽셀 → `INSUFFICIENT_DEPTH_PIXELS`. `[TEST PASS]`
6. **다중 표면 혼입 감지:** 단절된 원거리 배경/타 표면이 ROI에 섞이면 `multiSurfaceDetected = true` + `BACKGROUND_CONTAMINATED` 반환. (연속된 박스 인접면은 350mm 이상 빈 갭이 없으므로 유지) `[TEST PASS]` `[DEVICE REQUIRED]`

---

## 6. Geometry Estimation 분석 (`RgbdGeometryEstimator.kt`)

### 기존 엔진 연결 관계 `[FACT]`
- `DepthPointCloudGenerator.unprojectDepthPixel` + `validateCameraAxisConventions` (PHASE 6.x 좌표계 보존, 미스케일 Depth Intrinsics는 `resolveDepthIntrinsics`로 aspect 검증 후 스케일링)
- `PlaneDetector.detectPlanes` & `orthogonalityScore` (RANSAC 다중 평면)
- `BoxGeometryEstimator.estimateObb` (PCA / OBB)
- `BoxDimensionCalculator.fromObb` (world `+Y` ≥ 0.65 정렬 기반 W/L/H & CBM)
- `MeasurementConfidenceEvaluator.evaluate` (단일 프레임 기본 `frameCount = 1` 정직 반영)

### 8개 시나리오별 판정 매트릭스
| 시나리오 | `SurfaceObservationType` | 판정 상태 (`GeometryEstimationStatus`) | 검증 태그 |
|---|---|---|---|
| A. 박스 앞면만 관측 | `SINGLE_PLANE` | `INSUFFICIENT_GEOMETRY` | `[TEST PASS]` |
| B. 앞면 + 측면 관측 (수직 2면, 상단 없음) | `TWO_VERTICAL_PLANES` | 기본(PHASE 6.x 호환): 3축 extent ≥ 20mm·높이축 정렬·신뢰도 통과 시 가능 / 엄격(`requireTopPlaneForTwoPlanes=true`): `INSUFFICIENT_GEOMETRY` | `[TEST PASS]` `[DESIGN DECISION]` |
| C. 앞면 + 상단 관측 (수직+수평 2면) | `TOP_AND_SIDE_PLANES` | 3축 extent ≥ 20mm·직교성·신뢰도 충족 시 `GEOMETRY_READY` | `[TEST PASS]` |
| D. 앞면 + 측면 + 상단 관측 (3 직교 평면) | `THREE_ORTHOGONAL_PLANES` | `GEOMETRY_READY` (가장 완전한 3축 기하) | `[TEST PASS]` |
| E. 일부 모서리 가림 / 포인트 부족 | `NONE` / 부족 | `INSUFFICIENT_GEOMETRY` 또는 `LOW_CONFIDENCE` | `[TEST PASS]` |
| F. Depth Noise 과다 / 전체 무효 Depth | `NONE` | `INVALID_DEPTH` / `PLANE_DETECTION_FAILED` / `LOW_CONFIDENCE` | `[TEST PASS]` |
| G. 바닥·배경 혼입 | `NONE` | `BACKGROUND_CONTAMINATED` | `[TEST PASS]` |
| H. Height Axis 불확정 (대각선 기울임) | `THREE_ORTHOGONAL_PLANES` 등 | `HEIGHT_AXIS_UNRESOLVED` | `[TEST PASS]` |

### W/L/H 확정을 위한 필수 기하 조건 `[FACT]`
1. 유효 3D 포인트 수 ≥ `MeasurementConfig.minBoxPoints` (120)
2. RANSAC 평면 수 ≥ `MeasurementConfig.minPlanesForReady` (2) 및 각 평면 면적 프록시 ≥ `0.008 m²`
3. 평면 간 직교성 점수 ≥ `MeasurementConfig.minOrthoScoreForReady` (0.35)
4. OBB 3축 모두 물리적 최소 extent ≥ `20 mm` (`MIN_AXIS_EXTENT_M = 0.02f`) — 평면 조각 차단
5. World `+Y`와 OBB 축 중 하나의 정렬도 ≥ `0.65` (`heightAxisResolved = true`)
6. `MeasurementConfidenceEvaluator` 종합 신뢰도 ≥ `MeasurementConfig.minConfidenceForReady` (0.50) — 단일 프레임에서는 `frameCount=1`로 정직 계산

> **주의:** 두 평면만 관측된 경우(`TWO_VERTICAL_PLANES`는 상단 경계, `TOP_AND_SIDE_PLANES`는 가려진 측면 경계)는 이론적으로 가려진 치수가 과소 추정될 수 있으므로, 완전한 3면 관측은 PHASE 8-C 다중 프레임 누적으로 해결해야 한다. `[DESIGN DECISION]`

---

## 7. Fallback 실제 호출 경로 검증 (`RgbdMeasurementAdapter.kt` & `MainActivity.kt`)

### 실제 실행 경로 추적 `[FACT]`
1. **OpenCV 초기화 실패 / RGB 꼭짓점 검출 실패 / Session·Frame Sync 실패 / Coordinate Mapping 실패 / Depth Sampling 실패 / Geometry Estimation 실패 / Confidence 미달** — 7개 모든 실패 분기가 `RgbdMeasurementAdapter.fuseWithFallback` 내부의 `fallback(...)`으로 진입한다.
2. `fallback(...)`은 전달된 `depthFallbackProvider.invoke()`를 **실제로 호출**(`depthFallbackInvoked = true`)하여 최신 세션 유효 Depth `MeasurementOutcome`을 취득한다.
3. 반환된 Depth 결과에 대해 `rawDepthOutcome.alignmentStatus != "STALE_SESSION"` 및 `rawDepthOutcome.sessionId == activeSessionId`를 재검증한다.
4. 세션이 유효하고 기존 Depth 엔진이 `MEASUREMENT_READY`이면 기존 Depth의 `dimensions`, `confidence.score`, `planeCount`, `pointCloudCount`, `ready=true`, `lwhComputed=true`를 **변조 없이 원형 그대로 반환**한다 (`MeasurementMethod.DEPTH_FALLBACK`).
5. `MainActivity`에서 `MeasurementEngine.ingest()`/`measure()`는 RGB-D Worker와 완전히 독립 실행되며, RGB-D Worker는 `lastDisplayedOutcome`을 절대 수정하지 않는다. Reset/Tracking LOST 시 `cornerWorker.invalidate()`, `lastRgbdFusionResult = null`, `lastAcceptedRgbdSeq = 0L`, `measurementEngine.startNewSession()`이 함께 실행되어 이전 세션 결과가 재사용될 수 없다.
6. `RgbdHardeningAuditTest.t15`에서 7개 실패 분기 모두 `AtomicInteger` 카운터가 정확히 1씩 증가(총 7회 호출)하고, `t16`에서 기존 Depth READY 치수/CBM/신뢰도/평면수가 그대로 보존됨을 코드·테스트로 입증했다. `[TEST PASS]`

---

## 8. Measurement Contract 및 데이터 무결성

- **READY = false 불변식:** `RgbdFusionResult.init`에서 `estimatedDimensions == null && !lwhComputed` 강제; `MeasurementResultWriter.build`에서도 `width_mm = null`, `length_mm = null`, `height_mm = null`, `cbm = null`, `lwh_computed = false` 보장. `[FACT]` `[TEST PASS]`
- **READY = true 불변식:** `RgbdFusionResult.init`에서 `widthMm > 0`, `lengthMm > 0`, `heightMm > 0`, `cbm > 0`, `|cbm - cbmFromMm(W,L,H)| <= 1e-5` 강제 (`t17`에서 불일치 CBM 생성 시 `IllegalArgumentException` 확인). `[FACT]` `[TEST PASS]`
- **JSON 하위 호환성:** `MeasurementResult.rgbd_fusion_metadata: Map<String, Any?>? = null`은 optional nullable 필드이며, `rgbd_fusion_metadata` 필드를 전혀 모르는 레거시 DTO 소비자(`LegacyContractConsumer`)로 Gson 역직렬화 시 예외 없이 기존 모든 필드가 정확히 파싱됨을 `t18`로 입증. `[TEST PASS]`

---

## 9. 수정된 파일 및 수정 이유 `[FACT]`

| 파일 | 변경 구분 | 수정 이유 |
|---|---|---|
| `android/app/src/main/java/com/onnode/depthpoc/fusion/RgbdFusionModels.kt` | 수정 | `ArCoreTransformSample`, `CoordinateMappingComparison`, `MappingVerificationState.DEVICE_UNVERIFIED`, `SurfaceObservationType`, `GeometryEstimationStatus`(`GEOMETRY_READY`/`INVALID_DEPTH`/`BACKGROUND_CONTAMINATED`), READY CBM·양수 치수 불변식, 확장 metadata 키 추가 |
| `android/app/src/main/java/com/onnode/depthpoc/fusion/RgbdFrameSynchronizer.kt` | 수정 | 누락됐던 `depth-frame` skew 검사 추가, `activeSessionId`·`frameSequence` 단조 증가·오래된 프레임(`STALE_FRAME`) 거부 추가 |
| `android/app/src/main/java/com/onnode/depthpoc/fusion/RgbdCoordinateMapper.kt` | 수정 | GL-thread `captureArCoreTransformSample` + 아핀 선형성 검증, Pinhole Intrinsics와 이중 경로 비교(`mappingDifferencePixels`), `DEVICE_UNVERIFIED` 게이트, `INVALID_TRANSFORM` 거부, clamp 면적 붕괴 차단 |
| `android/app/src/main/java/com/onnode/depthpoc/fusion/RgbdDepthSampler.kt` | 수정 | 모든 휴리스틱 임계값 `SamplingParams` 분리, `INVALID_DEPTH` 구분, 외부 링 부재 시 이봉(bimodal) 배경 혼입 감지 |
| `android/app/src/main/java/com/onnode/depthpoc/fusion/RgbdGeometryEstimator.kt` | 수정 | 미스케일 Depth Intrinsics no-op 버그 수정(`resolveDepthIntrinsics`), 단일 프레임 `accumulatedFrameCount = 1` 정직화, `SurfaceObservationType` 분류, 최소 3축 extent(`20mm`) 검증 |
| `android/app/src/main/java/com/onnode/depthpoc/fusion/RgbdMeasurementAdapter.kt` | 수정 | 실제 호출 가능한 `depthFallbackProvider` 및 `depthFallbackInvoked` 도입, RGB/Packet/Depth 3중 `activeSessionId` 검증 및 stale 차단 |
| `android/app/src/main/java/com/onnode/depthpoc/ui/MainActivity.kt` | 최소 수정 | GL 스레드 `captureArCoreTransformSample` 호출, `activeSessionId`/`lastAcceptedRgbdSeq`/`depthFallbackProvider` 전달, Reset/Tracking LOST 시 sequence 초기화, debug 텍스트에 `verif`/`diffPx` 표시 (레이아웃/시각 디자인 0% 변경) |
| `android/app/build.gradle.kts` | 수정 | `versionCode = 8`, `versionName = "0.9.3-phase8b1"` |
| `android/app/src/test/java/com/onnode/depthpoc/fusion/RgbdGeometryFusionTest.kt` | 수정 | 강화된 `INVALID_DEPTH`/`GEOMETRY_READY`/단일프레임 계약에 맞춰 기존 14개 테스트 동기화 |
| `android/app/src/test/java/com/onnode/depthpoc/fusion/RgbdHardeningAuditTest.kt` | 신규 | PHASE 8-B.1 감사·강화 18개 단위 테스트 추가 (합성 데이터 전용) |

---

## 10. 신규 테스트 및 전체 테스트 결과

실행 명령: `./gradlew.bat :app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest --no-daemon` (JDK 17) `[FACT]`

| 테스트 스위트 | 테스트 수 | 실패 | 시간 | 구분 | 태그 |
|---|---:|---:|---:|---|---|
| `com.onnode.depthpoc.fusion.RgbdHardeningAuditTest` | 18 | 0 | 2.322s | PHASE 8-B.1 신규 (합성) | `[TEST PASS]` |
| `com.onnode.depthpoc.fusion.RgbdGeometryFusionTest` | 14 | 0 | 0.904s | PHASE 8-B 회귀 (합성) | `[TEST PASS]` |
| `com.onnode.depthpoc.corner.RgbBoxCornerDetectionTest` | 12 | 0 | 1.742s | PHASE 8-A/8-A.1 회귀 | `[TEST PASS]` |
| `com.onnode.depthpoc.measure.FrameProvenanceIntegrityTest` | 10 | 0 | 1.024s | PHASE 7-A.2 회귀 | `[TEST PASS]` |
| `com.onnode.depthpoc.measure.MeasurementMathTest` | 9 | 0 | 0.085s | PHASE 6.x 회귀 | `[TEST PASS]` |
| `com.onnode.depthpoc.measure.MeasurementReliabilityTest` | 32 | 0 | 6.231s | PHASE 6.x/7-A.1 회귀 | `[TEST PASS]` |
| `com.onnode.depthpoc.ui.UserMeasurementUiTest` | 12 | 0 | 0.197s | PHASE 7-B 회귀 | `[TEST PASS]` |
| **JVM Unit & Regression 합계** | **107** | **0** | — | **전체 통과** | **`[TEST PASS]`** |
| `OpenCvNativeRuntimeTest` (`androidTest`) | 1+ | — | — | APK 컴파일만 완료, Galaxy 미연결 미실행 | `[DEVICE REQUIRED]` |

> 모든 107개 통과 테스트는 **합성 데이터/JVM 단위 테스트**이며, 실기기 정확도 검증이 아니다. `[FACT]`

---

## 11. APK 빌드 결과 `[FACT]`

기존 PHASE 8-B APK는 덮어쓰지 않고 보존했으며, PHASE 8-B.1 APK를 별도 파일명으로 보관했다.

| APK 파일 | 크기 (bytes) | SHA-256 | 비고 |
|---|---:|---|---|
| `apk-output/OnNodeDepthPoC-PHASE8B1-arm64-debug.apk` | `29,136,459` | `DB006995B780D61E2166543A49DECE2C151452904600422611F4C5BC2DE53845` | PHASE 8-B.1 신규 (`versionCode=8`, `0.9.3-phase8b1`) |
| `apk-output/OnNodeDepthPoC-PHASE8B1-universal-debug.apk` | `143,152,783` | `F59FFFB65A7E07AE02F6C1C7F4634518F5A823B6B95B2D50BCA86D97A120888E` | PHASE 8-B.1 신규 Universal |
| `android/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk` | `361,341` | `17706A3935FE325964631A7B99948B739AC12A1E5B846FFC9894FDB0DACFFAF8` | Instrumentation 테스트 APK |
| `apk-output/OnNodeDepthPoC-PHASE8B-arm64-debug.apk` | `29,120,071` | `65046BBA2C3D6469D5890D9DEC35551FA92FD8D83E4D7BC86C6A69E991389026` | 기존 PHASE 8-B 무변경 보존 |
| `apk-output/OnNodeDepthPoC-PHASE8B-universal-debug.apk` | `143,136,395` | `EC19E46F22DCA8AD63303B7D1A4AE976CA95CB66C6482BCC6E0E4611A99D1738` | 기존 PHASE 8-B 무변경 보존 |

---

## 12. 실제 Galaxy 검증 필요 항목 `[DEVICE REQUIRED]`

1. **ARCore 2D Transform vs Pinhole Intrinsics 픽셀 오차 실측:** `debugPanel` 및 저장 JSON의 `mapping_difference_pixels`, `max_mapping_difference_pixels`, `arcore_linearity_residual_px` 분포 수집 (Y축 반전·crop 오프셋·렌즈 왜곡 유무 확인).
2. **실기기 RGB/Depth 해상도 및 Timestamp Skew 분포:** 실제 `rgb_resolution`, `depth_resolution`, `timestamp_difference_ns`, `depth_frame_skew_ns` 로그 수집 후 `maxDepthPoseSkewNs`(50ms) 적정성 검증.
3. **Depth Sampling 임계값 캘리브레이션:** 다양한 박스 크기(소/중/대), 거리(0.6m~2.0m), 바닥 재질, 조명 조건에서 `innerShrinkFactor`(8%), `outerRingScale`, `bimodalGapMm`(350mm), `backgroundSeparationMm`(250mm) 실측 튜닝.
4. **OpenCV Native Runtime Instrumentation 실행:** `adb shell am instrument ... OpenCvNativeRuntimeTest` 실기기 PASS 확인.
5. **실물 박스 3축 치수(W/L/H/CBM) 오차 검증:** 줄자 실측치 대비 Depth-only 및 RGB-D Fusion 오차 비교.
6. **실기기 Fallback 및 Reset/Tracking LOST 복구 테스트:** 어두운 환경·빠른 움직임·손 가림·Reset 연타 시 crash 및 stale READY 없음 확인.

---

## 13. PHASE 8-C 다중 프레임 누적 아키텍처 설계안 `[DESIGN DECISION]`

> 이번 단계에서는 구현하지 않으며, PHASE 8-C 착수 시 필요한 구조와 동일 박스 추적 검증 기준만 설계한다.

### 13.1 데이터 파이프라인 구조
```
[Per-Frame Synchronized Packet (Same ARCore Frame)]
  ├── RGB Corner Detection (2D Box Face + Confidence)
  ├── Verified RGB-D Mapping (ARCore 2D / Intrinsics, 실기기 검증 완료 후)
  ├── Box ROI Depth Sampling (Background/Outlier Filtered Pixels)
  └── Camera-Local Unprojection -> World Transform via ARCore Camera Pose (Session World Frame)
         │
         ▼
[Same-Object Association Gate (BoxInstanceTracker)]  <-- 미검증 시 누적 절대 금지
  ├── World Centroid Distance Gate (<= 0.15m from tracked box anchor)
  ├── RGB 2D Reprojection IoU Gate (projected tracked 3D bbox vs current RGB quad >= 0.45)
  ├── Pose Continuity / TrackingState == TRACKING Gate
  └── Reject / Start-New-Hypothesis on Association Failure
         │
         ▼
[Multi-Frame World Point Cloud Accumulator]
  ├── Session-Scoped World Coordinate Frame (Session ID bound)
  ├── 3D Voxel Grid Deduplication (voxel = 10~15mm, running centroid + hit count)
  ├── Statistical Outlier Removal (k-NN / voxel support count >= minObservations)
  ├── Ring-Buffer / TTL Eviction (maxFrames=30~40, maxVoxels=20,000, frame TTL=15s)
  └── Instant Clear on Tracking LOST / Session Reset / Anchor Drift
         │
         ▼
[Multi-View Plane Fusion & Box Reconstruction]
  ├── Per-Frame & Accumulated Plane Fusion (normal cosine >= 0.95, offset diff <= 25mm)
  ├── 3-Face Coverage Check (Top + Front + Side => THREE_ORTHOGONAL_PLANES)
  ├── Cross-Frame Dimension Stability (CV <= maxDimensionCv over >= minFrames)
  └── Final Dimension & CBM Gate -> Existing MeasurementContract
```

### 13.2 동일 물체(Same-Box) 추적 검증 전략 (핵심 위험 방지)
서로 다른 시점에서 촬영한 두 물체의 포인트 클라우드가 하나로 섞이는 사고를 막기 위해 **3중 일치 검증**을 필수로 둔다 `[DESIGN DECISION]`:
1. **3D World Anchor & Centroid Proximity:** 최초 프레임의 박스 3D 중심점에 ARCore Anchor(또는 Session World 좌표)를 고정하고, 신규 프레임 ROI 포인트 중심과의 3D 거리가 `0.15m`를 초과하면 누적 거부.
2. **3D-to-2D Reprojection Overlap:** 누적 중인 3D OBB/포인트 클라우드를 현재 프레임의 `Camera.pose` + `imageIntrinsics`로 RGB 평면에 재투영했을 때, 현재 프레임 RGB 검출 사각형과의 IoU가 임계치(예: `>= 0.45`) 미만이면 다른 박스/배경 오검출로 간주하고 누적 거부.
3. **Depth-Consistency Check:** 신규 프레임의 중앙 Depth와 기존 누적 박스 표면의 카메라 거리 차이가 물리적 허용치(예: `<= 0.15m`)를 초과하면 누적 거부.

### 13.3 수명주기·메모리·상태 관리
- **Tracking LOST:** 즉시 누적 버퍼 일시 정지 또는 폐기(`sessionValid = false`), 복구 시 ARCore 좌표계 드리프트 가능성이 있으므로 새 `sessionId` 발급 후 재누적 권장. `[DESIGN DECISION]`
- **Reset:** `sessionId++`, Voxel Map·Plane Cache·Tracker Anchor·Worker Queue 동기 초기화. `[DESIGN DECISION]`
- **메모리 상한:** 고정 상한 Voxel HashMap(`<= 20,000` voxels, 프레임당 상한 `<= 2,500` pts) + 오래된 프레임 TTL 만료로 OOM 방지. `[DESIGN DECISION]`

---

## 14. 남은 위험 요소

1. **좌표 정합 실기기 미검증 (`DEVICE_UNVERIFIED`):** ARCore `TEXTURE_NORMALIZED`와 `Depth16` 간 디바이스별 미세 crop/축 차이 및 렌즈 왜곡 영향이 아직 Galaxy에서 실측되지 않음. `[DEVICE REQUIRED]`
2. **단일 시점 2평면 기하 한계:** 한 시점에서 박스 2면만 보이면 가려진 3번째 축 길이가 불완전할 수 있음 (PHASE 8-C 다중 시점 누적으로 해결 필요). `[FACT]`
3. **RGB 검출의 박스-유사 사각형 오검출:** 바닥 타일, 포스터, 테이블 상판 등 평면 사각형이 RGB 검출을 통과할 수 있음 — 현재 `SINGLE_PLANE` → `INSUFFICIENT_GEOMETRY`로 3D 단계에서 차단되지만, 실환경 검증이 필요함. `[DEVICE REQUIRED]`
4. **휴리스틱 임계값 미캘리브레이션:** `SamplingParams` 기본값이 합성 데이터 기준이므로 실기기 Depth 노이즈 특성에 맞춘 튜닝 필요. `[DEVICE REQUIRED]`

---

## 15. PHASE 8-C 진입 조건 판정

| # | PHASE 8-C 진입 조건 | 현재 상태 | 판정 |
|---:|---|---|---|
| 1 | RGB-D 좌표 변환 방식의 기술적 타당성 확보 | 이중 경로(ARCore 2D Transform + Pinhole Intrinsics) 구현·비교 진단 완료, **단 Galaxy 실기기 오차 미검증(`DEVICE_UNVERIFIED`)** | **보류 (`[DEVICE REQUIRED]`)** |
| 2 | Frame Synchronization 구조 검증 | Session·FrameID·Seq·3중 Skew·Stale Frame 차단 구현 및 합성 테스트 통과, **실기기 skew 분포 미측정** | **코드 완료 / 실기기 미검증 (`[DEVICE REQUIRED]`)** |
| 3 | Depth Sampling 실패 조건 명확화 | `INVALID_DEPTH`, `INSUFFICIENT_DEPTH_PIXELS`, `BACKGROUND_CONTAMINATED`, `HIGH_OUTLIER_RATIO` 분리 및 설정화 완료 | **코드 완료 (`[TEST PASS]`) / 튜닝 `[DEVICE REQUIRED]`** |
| 4 | Geometry Estimation READY 조건 명확화 | 8개 시나리오 구분, 미스케일 버그·단일프레임 신뢰도 부풀림 수정, 3축 최소 extent 및 Height Axis 검증 완료 | **통과 (합성 `[TEST PASS]`)** |
| 5 | 기존 Depth Fallback 경로 검증 | 7개 전 실패 분기에서 `depthFallbackProvider` 실제 호출 + 세션 검증 + 기존 Depth READY 원형 보존 입증 | **통과 (`[TEST PASS]`)** |
| 6 | READY 데이터 무결성 확인 | READY=false(null/false), READY=true(양수 W/L/H, CBM 일치), JSON 하위 호환성 테스트 통과 | **통과 (`[TEST PASS]`)** |
| 7 | 기존 Regression Test 통과 | 전체 **107/107** Unit & Regression Test 통과 (실패 0) | **통과 (`[TEST PASS]`)** |
| 8 | 다중 프레임 누적 설계 완료 | 섹션 13에 World 누적·3중 동일 박스 추적·Voxel/TTL·Tracking LOST/Reset 설계 완료 | **통과 (`[DESIGN DECISION]`)** |

### 최종 판정
- **코드·아키텍처·단위/회귀 테스트 기반:** PHASE 8-B.1 목표 달성 완료 (**107/107 PASS**, 보호 파일 무변경, PHASE 8-B.1 APK 빌드 성공). `[FACT]` `[TEST PASS]`
- **PHASE 8-C 진입 여부:** **조건부 보류 (Galaxy 실기기 1차 검증 선행 필수 `[DEVICE REQUIRED]`)** — 실기기에서 `mapping_difference_pixels`, 실제 RGB/Depth 해상도·skew 분포, OpenCV native runtime을 확인한 뒤 PHASE 8-C 구현에 진입하는 것을 권장합니다. PHASE 8-C 구현은 시작하지 않고 종료합니다.
