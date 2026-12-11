# PHASE 8-B — RGB-D Box Geometry Fusion & Depth-Assisted Dimension Estimation Report

**작성일:** 2026-12-10  
**versionCode:** `7` / **versionName:** `0.9.2-phase8b`  
**applicationId:** `com.onnode.depthpoc`  
**Git Branch / HEAD:** `main` / `888c1446e74f2c4602f5616457fd76445dad7c55` `[FACT]`

---

## 1. 기존 코드 분석 (A~H)

| 항목 | 분석 결과 | 태그 |
|---|---|---|
| A. RGB 이미지 해상도/좌표계 | `Frame.acquireCameraImage()` (`YUV_420_888`, Y-plane). CPU 이미지 좌표계(`Coordinates2d.IMAGE_PIXELS`, 좌상단 원점), 해상도는 기기별(보통 640×480 등). 실기기 해상도는 기기 미연결로 미실측 | `[FACT]` (코드) / `[UNKNOWN]` (Galaxy 실해상도) |
| B. Depth16 해상도/좌표계 | `Frame.acquireDepthImage16Bits()` (uint16 mm). GPU 텍스처 비율 정렬(`Camera.textureIntrinsics` 스케일). `X=(u-cx)*d/fx, Y=(cy-v)*d/fy, Z=-d` | `[FACT]` |
| C. 동일 ARCore Frame 획득 여부 | `ArCoreSessionManager.onDrawFrame()`의 단일 `Session.update()` `Frame`에서 `DepthAcquisition.acquire(frame)`과 `RgbImageAcquisition.acquire(frame)` 모두 호출 | `[FACT]` |
| D. Timestamp & Frame ID 연결 | `frame.timestamp`, `rgbImage.timestamp`, `depthImage.timestamp`, 단조 증가 `frameSequence` 및 `sessionId`를 `RgbDepthFramePacket`으로 결합 가능. 단, 물리적 센서 노출 동기화 오차는 실측 필요 | `[FACT]` / `[DEVICE REQUIRED]` |
| E. Camera Intrinsics 적용 | RGB는 `Camera.imageIntrinsics`, Depth는 `Camera.textureIntrinsics` (Depth 해상도 스케일). 둘 다 `fx/fy/cx/cy/imageDimensions` 제공 | `[FACT]` |
| F. Crop / Rotation / Display Transform | 디스플레이 회전·Aspect-Fill 크롭은 프리뷰용이며, RGB 검출 좌표는 원본 CPU 이미지 기준 보관. 사전 회전/크롭 적용 시 `undoRgbTransform`으로 역변환 | `[FACT]` |
| G. RGB → Depth 좌표 변환 근거 | 단순 비율 변환 금지. (1) ARCore 공식 `Frame.transformCoordinates2d(IMAGE_PIXELS → TEXTURE_NORMALIZED)` → Depth W×H 스케일, 또는 (2) 동일 광학 중심 Pinhole Intrinsics 광선 투영 ($K_{\text{rgb}}^{-1} \rightarrow K_{\text{depth}}$) + aspect mismatch 검증 | `[FACT]` (수학/API) / `[DEVICE REQUIRED]` (실기기 정합) |
| H. 기존 엔진 안전 인터페이스 | 기존 `MeasurementEngine`을 수정하지 않고 독립 `RgbdMeasurementAdapter`로 감싸며, 실패 시 기존 Depth-only 결과로 자동 Fallback + `MeasurementContract` optional `rgbd_fusion_metadata` 추가 | `[FACT]` |

---

## 2. 아키텍처 변경 사항 `[FACT]`

- 기존 `MeasurementEngine`, `TimestampGate`, `DepthAcquisition`, `ArCoreSessionManager`, `BackgroundRenderer`, `PlaneDetector`, `BoxGeometryEstimator`, `BoxDimensionCalculator`, READY 게이트, 사용자 UI 디자인을 **수정하지 않고 그대로 보존**.
- 독립 패키지 `com.onnode.depthpoc.fusion`을 신설하여:
  `RgbDepthFramePacket` → `RgbdFrameSynchronizer` → `RgbdCoordinateMapper` → `RgbdDepthSampler` → `RgbdGeometryEstimator` → `RgbdMeasurementAdapter` (실패 시 기존 Depth Fallback) 파이프라인 구성.

---

## 3. 신규 및 수정 파일 `[FACT]`

### 신규 파일
- `android/app/src/main/java/com/onnode/depthpoc/fusion/RgbdFusionModels.kt`
- `android/app/src/main/java/com/onnode/depthpoc/fusion/RgbdFrameSynchronizer.kt`
- `android/app/src/main/java/com/onnode/depthpoc/fusion/RgbdCoordinateMapper.kt`
- `android/app/src/main/java/com/onnode/depthpoc/fusion/RgbdDepthSampler.kt`
- `android/app/src/main/java/com/onnode/depthpoc/fusion/RgbdGeometryEstimator.kt`
- `android/app/src/main/java/com/onnode/depthpoc/fusion/RgbdMeasurementAdapter.kt`
- `android/app/src/test/java/com/onnode/depthpoc/fusion/RgbdGeometryFusionTest.kt`
- `docs/PHASE_8B_RGB_DEPTH_GEOMETRY_FUSION_REPORT.md`

### 최소 수정
- `android/app/src/main/java/com/onnode/depthpoc/data/MeasurementContract.kt` — optional `rgbd_fusion_metadata: Map<String, Any?>? = null` 추가 (기존 JSON Contract 하위 호환)
- `android/app/src/main/java/com/onnode/depthpoc/data/MeasurementResultWriter.kt` — optional `rgbdFusion: RgbdFusionResult? = null` 파라미터 추가
- `android/app/src/main/java/com/onnode/depthpoc/ui/MainActivity.kt` — GL에서 `RgbDepthFramePacket` 조립, Worker에서 `RgbdMeasurementAdapter.fuseWithFallback` 실행 및 Debug 패널(`txtCornerDebug`)에 RGB-D Fusion 진단 출력 (일반 사용자 UI·디자인 무변경)
- `android/app/build.gradle.kts` — `versionCode = 7`, `versionName = "0.9.2-phase8b"`

---

## 4. RGB / Depth Frame 관계 (`RgbdFrameSynchronizer`) `[FACT]`

- 검증 항목:
  1. `sessionId == rgbSessionId == depthSessionId` (`SESSION_MISMATCH` 차단)
  2. `rgbFrameId == depthFrameId` (`FRAME_ID_MISMATCH` 차단 — timestamp가 동일해도 다른 Frame이면 거부)
  3. `frameTimestampNs`, `rgbImageTimestampNs`, `depthImageTimestampNs` 모두 `> 0` (`TIMESTAMP_UNVERIFIABLE` 차단)
  4. `|rgbTs - depthTs| <= maxDepthPoseSkewNs` 및 `|frameTs - rgbTs| <= maxDepthPoseSkewNs` (`TIMESTAMP_MISMATCH` 차단)
- 시간적 정합(`SYNCHRONIZED_SAME_FRAME`)은 공간적 정합을 자동 보장하지 않으며, 반드시 다음 단계 `RgbdCoordinateMapper` 검증을 통과해야 함.

---

## 5. 좌표 변환 방식과 근거 (`RgbdCoordinateMapper`) `[FACT]`

- 단순 `depthW / rgbW` 비율 변환을 **사용하지 않음**.
- **경로 1 (ARCore 공식 2D 변환):** `Frame.transformCoordinates2d(IMAGE_PIXELS → TEXTURE_NORMALIZED)` 결과를 Depth W×H로 스케일 (`MAPPED_ARCORE_2D_TRANSFORM`).
- **경로 2 (Pinhole Intrinsics 광선 투영):** $K_{\text{rgb}}$ (`imageIntrinsics`)와 $K_{\text{depth}}$ (`textureIntrinsics`)가 모두 유효하고 aspect mismatch ≤ `maxIntrinsicsAspectMismatch`일 때, 선택적 회전/크롭 역변환(`undoRgbTransform`) 후 $(x_n, y_n) = ((u_r - c_{x,r})/f_{x,r}, (v_r - c_{y,r})/f_{y,r}) \rightarrow (u_d, v_d) = (x_n f_{x,d} + c_{x,d}, y_n f_{y,d} + c_{y,d})$ (`MAPPED_INTRINSICS_RAY`).
- Intrinsics 누락(`INTRINSICS_MISSING`), aspect 불일치(`ASPECT_MISMATCH`), Depth 경계 이탈(`OUT_OF_BOUNDS`) 시 즉시 거부.

---

## 6. Depth Sampling 방식 (`RgbdDepthSampler`) `[FACT]`

- 매핑된 Depth 볼록 사각형을 중심 기준 8% 안쪽으로 축소(erode)하여 경계 밖 바닥/배경 픽셀 차단.
- `0`, `< minDepthMm`, `> maxDepthMm` 무효값 제거 (`validDepthPixelCount`, `invalidDepthPixelCount` 기록).
- 외부 링(112%~128%) 배경 median과 내부 샘플을 대조해 배경 혼입 비율 `> 35%`이면 `BACKGROUND_CONTAMINATED`로 거부.
- Median + MAD (`threshold = max(60mm, 3.0 * 1.4826 * MAD)`) 이상치 제거 (`outlierRatio`, `medianDepthMm`, `depthStdDevMm` 기록).
- 최소 유효 픽셀(`< 40`), 유효 비율(`< 30%`), 이상치 비율(`> 45%`) 기준 미달 시 실패 처리.

---

## 7. Geometry Estimation 방식 (`RgbdGeometryEstimator`) `[FACT]`

- 기존 PHASE 6.x 좌표계(`DepthPointCloudGenerator.unprojectDepthPixel` + 4×4 `Pose` 월드 변환)와 `PlaneDetector`(RANSAC), `BoxGeometryEstimator`(PCA/OBB), `BoxDimensionCalculator`, `MeasurementConfidenceEvaluator`를 그대로 재사용.
- **단일 평면에 동일 Depth를 입혀 3D 박스로 간주하는 행위 금지:**
  - 포인트 `< minBoxPoints` 또는 평면 수 `< minPlanesForReady (2)` 또는 직교성/면적 미달 시 **`INSUFFICIENT_GEOMETRY`** 반환.
  - `heightAxisResolved == false` → `HEIGHT_AXIS_UNRESOLVED`, 신뢰도 미달 → `LOW_CONFIDENCE`.

---

## 8. MeasurementEngine 연결 방식 & Fallback (`RgbdMeasurementAdapter`) `[FACT]`

- 기존 `MeasurementEngine`을 수정하지 않고 `RgbdMeasurementAdapter.fuseWithFallback()`로 연동.
- **Fallback 발동 조건:** OpenCV 미초기화, RGB 꼭짓점 미검출, Frame 동기화 실패, 좌표 매핑 실패, Depth 샘플링 실패, 3D 기하 추정 실패, Confidence 미달.
- Fallback 시 `measurementMethod = DEPTH_FALLBACK`, `depthFallbackUsed = true`로 기존 Depth 엔진 결과로 복귀하며 Depth 측정 경로에 영향을 주지 않음.
- **READY 불변식:** `ready == false`일 때 `estimatedDimensions = null`, `lwhComputed = false` 강제 (`init` 블록 `require` 검증 포함).

---

## 9. 테스트 결과

### Unit & Regression Tests (합성 데이터, JVM) — `[TEST PASS]`
명령: `./gradlew :app:testDebugUnitTest` (JDK 17) — **BUILD SUCCESSFUL**

| Test Suite | Tests | Failures | Errors | 구분 |
|---|---:|---:|---:|---|
| `RgbdGeometryFusionTest` (신규 14종) | 14 | 0 | 0 | `[TEST PASS]` (합성 데이터) |
| `RgbBoxCornerDetectionTest` | 12 | 0 | 0 | `[TEST PASS]` (회귀) |
| `FrameProvenanceIntegrityTest` | 10 | 0 | 0 | `[TEST PASS]` (회귀) |
| `MeasurementMathTest` | 9 | 0 | 0 | `[TEST PASS]` (회귀) |
| `MeasurementReliabilityTest` | 32 | 0 | 0 | `[TEST PASS]` (회귀) |
| `UserMeasurementUiTest` | 12 | 0 | 0 | `[TEST PASS]` (회귀) |
| **합계** | **89** | **0** | **0** | **`[TEST PASS]`** |

### Instrumentation Tests (`OpenCvNativeRuntimeTest`)
- `:app:assembleDebugAndroidTest` 빌드 성공 `[FACT]`
- 실기기 미연결로 실행 미수행 → `[DEVICE REQUIRED]` (PASS로 표시하지 않음)

*주의: 위 14개 `RgbdGeometryFusionTest`는 합성 데이터 기반 단위 테스트이며 실기기 정확도 검증 결과가 아닙니다.*

---

## 10. 빌드 결과 `[FACT]`

명령: `./gradlew :app:assembleDebug` — **BUILD SUCCESSFUL**

| APK | 크기 | applicationId | versionCode / Name | SHA-256 |
|---|---:|---|---|---|
| `apk-output/OnNodeDepthPoC-PHASE8B-arm64-debug.apk` | `29,120,071` bytes (~27.8 MB) | `com.onnode.depthpoc` | `7` / `0.9.2-phase8b` | `65046BBA2C3D6469D5890D9DEC35551FA92FD8D83E4D7BC86C6A69E991389026` |
| `apk-output/OnNodeDepthPoC-PHASE8B-universal-debug.apk` | `143,136,395` bytes (~136.5 MB) | `com.onnode.depthpoc` | `7` / `0.9.2-phase8b` | `EC19E46F22DCA8AD63303B7D1A4AE976CA95CB66C6482BCC6E0E4611A99D1738` |

---

## 11. 남은 위험 요소 및 실제 기기 검증 필요 항목

| 항목 | 상태 |
|---|---|
| 단일 프레임 RGB 2D 사각형 내부 Depth는 한 면(단일 평면)만 관측되는 경우가 많아 `INSUFFICIENT_GEOMETRY` → Depth Fallback이 빈번할 수 있음 (다각도 누적 RGB-D 융합은 향후 과제) | `[FACT]` (설계상 의도된 안전 동작) |
| Galaxy 실기기에서 `Camera.imageIntrinsics` ↔ `Camera.textureIntrinsics` 광선 투영 정합 오차 및 `Frame.transformCoordinates2d` 비교 | `[DEVICE REQUIRED]` |
| Galaxy 실기기에서 `rgbImageTimestampNs` vs `depthImageTimestampNs` 실제 스큐 분포 | `[DEVICE REQUIRED]` |
| 실기기 OpenCV Native 실행 (`OpenCvNativeRuntimeTest`) 및 FPS/발열/안정성 | `[DEVICE REQUIRED]` |
| 실제 박스(소·중·대) 대상 줄자 실측 대비 오차율 검증 | `[DEVICE REQUIRED]` / `[UNKNOWN]` |

---

## 12. 다음 단계 제안

1. Galaxy 실기기를 USB 디버깅 연결하여 `OnNodeDepthPoC-PHASE8B-arm64-debug.apk` 설치 및 `connectedDebugAndroidTest` 실행
2. Debug 패널의 `RGB-D Fusion` 로그에서 실기기 `sync` / `map` / `samp` / `geom` / `fb` 상태 및 `timestampDifferenceNs` 분포 수집
3. 실기기 데이터 확인 후 PHASE 8-C(RGB-Depth 실제 동기화 기준 보정 및 다중 시점 RGB-D 누적) 진행 여부 결정

**PHASE 8-B 코드 구현·단위/회귀 테스트·APK 빌드·보고서 완료. PHASE 8-C는 시작하지 않고 대기합니다.**
