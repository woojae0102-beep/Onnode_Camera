# PHASE 8-D — Galaxy Device Validation Harness, RGB-Depth Alignment Diagnostics & Raw Capture Report

- **Project:** `OnNode_Dual_Platform_Depth_PoC`
- **Phase:** PHASE 8-D (`versionCode = 10`, `versionName = "0.9.5-phase8d"`, `applicationId = "com.onnode.depthpoc"`)
- **Report Date:** 2026-12-10
- **Overall Status Summary:**
  - 코드 구현 / 단위·회귀 테스트(153/153) / Instrumentation APK 컴파일 / Debug APK 빌드: `[FACT]` `[TEST PASS]` **완료**
  - Galaxy 실기기 설치 / 실행 / Raw 데이터 수집 / OpenCV 실기기 실행 / Ground Truth 실측 검증: `[NOT TESTED]` `[BLOCKED]` **미수행 (USB/ADB 연결 실기기 부재)**
  - 실기기 검증 등급 부여 여부: **`DEVICE_VERIFIED` 미부여** (`[UNCALIBRATED]`, `[BLOCKED]`)

---

## 태그 정의

- `[FACT]`: 실제 저장소 소스, 빌드 산출물 또는 명령 실행 결과로 직접 확인된 사실
- `[TEST PASS]`: 해당 테스트가 실제 실행되어 통과함
- `[DEVICE VERIFIED]`: 실제 Galaxy ARM64 기기에서 직접 실행·검증 완료
- `[DEVICE CAPTURED UNVERIFIED]`: 실제 Galaxy에서 수집되었으나 정확도·정합 검증 전 상태
- `[NOT TESTED]`: 이번 단계에서 실행하지 않음
- `[UNCALIBRATED]`: 실기기 실측 기반 보정 전 상태
- `[BLOCKED]`: 선행 조건(예: Galaxy 실기기 ADB 연결) 미충족으로 실행 불가

---

## 1. Git 상태 및 저장소 감사

- `[FACT]` **Git Branch:** `main`
- `[FACT]` **Git HEAD:** `888c1446e74f2c4602f5616457fd76445dad7c55`
- `[FACT]` **작업 트리 정책 준수:** `git reset`, `git checkout`, `git clean`, `git stash` 미실행. 기존 PHASE 7-A ~ 8-C 미커밋 변경사항 및 기존 APK 13종 전부 무손실 보존.
- `[FACT]` **기존 아키텍처 감사 결과:**
  - ARCore Session 초기화 및 Frame 획득: `ArCoreSessionManager.kt`가 `Session` 생성 및 `Config.DepthMode.AUTOMATIC` 활성화, `MainActivity.kt`의 `GLSurfaceView.Renderer.onDrawFrame`에서 `session.update()` 호출.
  - RGB Camera Image 획득: `frame.acquireCameraImage()` (`ImageFormat.YUV_420_888`, GL 스레드에서 즉시 Y plane 추출 후 `close()`).
  - Depth16 획득: `DepthAcquisition.kt`에서 `frame.acquireDepthImage16Bits()` 호출, 16-bit millimeter + 상위 3-bit confidence 마스크 규칙 사용.
  - Camera Pose & Intrinsics 획득: `frame.camera.pose`, `frame.camera.imageIntrinsics`, `frame.camera.textureIntrinsics`.
  - OpenCV Native 초기화: `OpenCvInitializer.kt`에서 `OpenCVLoader.initLocal()` 호출, `arm64-v8a` 등 ABI split 적용.
  - 기존 Instrumentation Test: `android/app/src/androidTest/java/com/onnode/depthpoc/corner/OpenCvNativeRuntimeTest.kt` 존재.
  - 기존 PHASE 8-C 산출물: `com.onnode.depthpoc.multiframe.*` 10개 파일 + `MultiFrameRgbdFusionTest.kt` (22개 테스트, 누적 129개) + `OnNodeDepthPoC-PHASE8C-{arm64,universal}-debug.apk` 보존 확인.

---

## 2. 기존 코드 변경 여부

- `[FACT]` **수정 금지 대상 전체 0줄 변경 확인:**
  - `MeasurementEngine.kt`: **미수정**
  - `TimestampGate.kt`: **미수정**
  - `DepthAcquisition.kt`: **미수정**
  - `MeasurementContract.kt`: **미수정**
  - `MeasurementResultWriter.kt`: **미수정**
  - `MainActivity.kt`: **미수정**
  - `DimensionDisplay.kt`: **미수정**
  - `UserStatusMapper.kt`: **미수정**
  - `fusion/` 전체: **미수정**
  - `corner/` 전체: **미수정**
  - `multiframe/` 전체: **미수정**
  - `src/main/AndroidManifest.xml` 및 기존 XML 레이아웃 (`activity_main.xml`, `strings.xml` 등) 전체: **미수정**
- `[FACT]` **유일하게 수정된 기존 파일:**
  - `android/app/build.gradle.kts` — 버전 정보만 상향 (`versionCode = 9 → 10`, `versionName = "0.9.4-phase8c" → "0.9.5-phase8d"`).
- `[FACT]` **정책 불변 확인:**
  - 최종 `MEASUREMENT_READY` 조건, `lwh_computed`, `isProductionReady`, `DEVICE_UNVERIFIED` 차단 정책, Tracking `LOST` 처리 정책, Reset/Session 무효화 정책, 기존 Depth 엔진 계산 방식 및 기존 앱 UI/레이아웃 일체 무변경.

---

## 3. 신규 파일 목록

`[FACT]` PHASE 8-D에서 신규 추가된 파일 전체 (총 13개, 본 보고서 포함):

| 구분 | 경로 | 라인 수 | 바이트 | 역할 |
|---|---|---:|---:|---|
| Core Models | `android/app/src/main/java/com/onnode/depthpoc/devicevalidation/DeviceValidationModels.kt` | 206 | 7,641 | 19개 Raw API 필드 모델, `CaptureVerificationTag.DEVICE_CAPTURED_UNVERIFIED`, `GroundTruthBoxRecord` |
| Session Mgmt | `android/app/src/main/java/com/onnode/depthpoc/devicevalidation/DeviceValidationSession.kt` | 148 | 4,527 | 세션 ID 생성·분리, 상태 머신(`IDLE`~`FAILED`), Reset 및 Session/Sequence 검증 |
| Frame Capture | `android/app/src/main/java/com/onnode/depthpoc/devicevalidation/DeviceFrameCapture.kt` | 223 | 9,483 | ARCore `Frame` 기반 19개 Raw 항목 비추정 수집, 무손실 16-bit Depth16 추출 |
| Alignment Diag | `android/app/src/main/java/com/onnode/depthpoc/devicevalidation/DeviceRgbDepthAlignmentDiagnostic.kt` | 310 | 12,947 | ARCore `transformCoordinates2d` vs Pinhole Intrinsics 비교 진단(비율 fallback 금지) |
| Pose Diag | `android/app/src/main/java/com/onnode/depthpoc/devicevalidation/DevicePoseDiagnostic.kt` | 156 | 5,418 | Camera Pose 변화량, Tracking LOST 체인 분리, 재관측 World drift 계산 |
| Storage | `android/app/src/main/java/com/onnode/depthpoc/devicevalidation/DeviceCaptureStorage.kt` | 333 | 15,111 | `session_<id>/` 무손실 저장(RAW Y + Depth16 LE + JSONL + SHA-256 + 용량 제한) |
| Exporter | `android/app/src/main/java/com/onnode/depthpoc/devicevalidation/DeviceCaptureExporter.kt` | 109 | 4,458 | 비덮어쓰기 ZIP 내보내기(`manifest.json` + 전체 SHA-256 포함) |
| Debug Manifest | `android/app/src/debug/AndroidManifest.xml` | 12 | 590 | `src/main` 무변경 Debug 전용 `DeviceValidationDebugActivity` 등록 |
| Debug Activity | `android/app/src/debug/java/com/onnode/depthpoc/devicevalidation/DeviceValidationDebugActivity.kt` | 324 | 13,054 | 기존 UI와 완전 분리된 Debug 전용 진단/캡처/ZIP Export 화면 |
| AndroidTest | `android/app/src/androidTest/java/com/onnode/depthpoc/devicevalidation/DeviceOpenCvValidationTest.kt` | 116 | 4,755 | Galaxy ARM64 실기기 OpenCV 20회 반복 + 4-Corner + 기기 정보 로깅 테스트 |
| Unit Tests | `android/app/src/test/java/com/onnode/depthpoc/devicevalidation/DeviceValidationHarnessTest.kt` | 528 | 24,529 | PHASE 8-D 24개 단위 및 회귀 테스트 |
| Protocol Doc | `docs/PHASE_8D_GALAXY_DEVICE_VALIDATION_PROTOCOL.md` | 83 | 5,485 | Test A ~ G 실기기 검증 프로토콜 문서 |
| Final Report | `docs/PHASE_8D_GALAXY_DEVICE_VALIDATION_REPORT.md` | - | - | 본 최종 보고서 |

---

## 4. 진단 데이터 수집 구조

- `[FACT]` **세션 격리 (`DeviceValidationSession`):**
  - 상태 머신: `IDLE → READY_TO_CAPTURE → CAPTURING → STOPPING → COMPLETED / FAILED`.
  - 세션 생성 시 고유 `validationSessionId` 발급 및 바인딩된 `arCoreSessionId`와 단조 증가 `frameSequence`를 강제 검사하여 세션 혼합 및 중지 후 프레임 유입을 원천 차단.
  - `reset()` 호출 시 모든 캡처 상태 및 카운터를 초기화.
- `[FACT]` **19개 Raw 항목 비추정 수집 (`DeviceFrameCapture`):**
  1. RGB Camera Image (`RawRgbPlaneData`, YUV_420_888 원본 Y plane + 변환 여부 `convertedToJpeg=false` 명시)
  2. Depth16 Image (`RawDepth16Data`, 원본 16-bit Little-Endian 무손실 바이트 배열, 8-bit 축소 변환 절대 금지)
  3. RGB Timestamp (`image.timestamp`)
  4. Depth Timestamp (`depthImage.timestamp`)
  5. Frame Timestamp (`frame.timestamp`)
  6. Frame Sequence (세션별 단조 증가 시퀀스)
  7. Camera Pose (`tx, ty, tz, qx, qy, qz, qw`)
  8. Camera Intrinsics
  9. Image Intrinsics (`camera.imageIntrinsics`)
  10. Texture Intrinsics (`camera.textureIntrinsics`)
  11. RGB Image Resolution (`width x height`)
  12. Depth Image Resolution (`width x height`)
  13. Image Row Stride
  14. Image Pixel Stride
  15. Depth Row Stride
  16. Depth Pixel Stride
  17. Tracking State (`TRACKING`, `PAUSED`, `STOPPED` 등)
  18. ARCore Session ID
  19. Capture Timestamp (`System.currentTimeMillis()`)
  - 모든 필드를 `CapturedField<T>`로 감싸 `ACQUIRED_VALID`, `ACQUIRED_INVALID`, `API_RETURNED_NULL`, `API_UNAVAILABLE_OR_FAILED`, `NOT_PROVIDED_BY_API` 5가지 상태를 구분 기록. API 미제공 값은 임의 추정하지 않음.
- `[FACT]` **로컬 저장 및 ZIP 내보내기 (`DeviceCaptureStorage`, `DeviceCaptureExporter`):**
  - 디렉터리 구조: `session_<sessionId>/` 하위에 `manifest.json`, `frames.jsonl`, `rgb/*.yuv_y.bin`, `depth16/*.depth16.bin`, `diagnostics/`(`alignment_*.json`, `pose_summary.json`, `timestamp_summary.json`), `ground_truth.json`, `checksums.sha256` 저장.
  - 모든 생성 파일에 SHA-256 체크섬을 산출·기록하고 `verifyAllChecksums()`로 무결성 검증 가능.
  - 용량 상한(`maxStorageBytes`) 초과 및 I/O 실패 시 크래시 없이 실패 결과를 반환하며, ZIP 내보내기 파일명은 `onnode_8d_session_<sessionId>_<yyyyMMdd_HHmmss>.zip`으로 기존 파일 덮어쓰기를 거부함.
- `[FACT]` **DEVICE_UNVERIFIED 안전 정책:**
  - 모든 수집 프레임은 `CaptureVerificationTag.DEVICE_CAPTURED_UNVERIFIED` 고정 태그를 부여받음.
  - `toMultiFrameVerificationState()`는 항상 `InputVerificationState.DEVICE_UNVERIFIED`를 반환하여, 실기기 원본이 `SYNTHETIC_VERIFIED`로 위장되거나 `MultiFrameInputValidator` / `MeasurementEngine`에 생산용 입력으로 전달되는 경로를 원천 차단함.
- `[FACT]` **Debug 전용 실행 인터페이스 (`src/debug/`):**
  - `DeviceValidationDebugActivity`는 `src/debug/` 소스셋에만 존재하여 기존 `MainActivity` 및 XML 레이아웃에 0% 영향.
  - ARCore 연결 상태, OpenCV Native 상태, Capture Start/Stop, Frame 수, RGB/Depth Timestamp Skew, Mapping/Pose 요약, Tracking State, Export ZIP 기능만 제공하며 치수 결과를 표시하지 않음.
  - 실기기 실행 명령: `adb shell am start -n com.onnode.depthpoc/com.onnode.depthpoc.devicevalidation.DeviceValidationDebugActivity`

---

## 5. RGB-Depth 정합 진단 방식

- `[FACT]` **이중 경로 비교 (`DeviceRgbDepthAlignmentDiagnostic`):**
  - **경로 1:** ARCore `transformCoordinates2d(IMAGE_PIXELS -> TEXTURE_NORMALIZED)` 샘플(`ArCoreTransformSample`)을 Depth 해상도 격자로 변환.
  - **경로 2:** Camera/Image Intrinsics 기반 Pinhole 투영 (`RGB pixel -> normalized camera ray -> Depth pixel`).
  - **임의 비율 fallback 금지:** 두 경로 모두 불가능하거나 입력/intrinsics/해상도가 비정상인 경우 임의의 `(depthW/rgbW)` 비율 변환으로 대체하지 않고 실패(`NO_VALID_MAPPING_METHOD` / `RGB_OUT_OF_BOUNDS` 등)로 기록.
- `[FACT]` **기록 항목:**
  - 원본 RGB 좌표 `(rgbX, rgbY)`, 변환된 Depth 좌표(ARCore 경로 / Pinhole 경로), 변환 방식, RGB/Depth 이미지 범위 내 여부, X축/Y축 방향 일관성(`xAxisDirectionMatches`, `yAxisDirectionMatches`), 추정 `cropOffsetPx`, 두 방식 간 `mappingDifferencePixels`, `validMappingCount`, `invalidMappingCount`.
- `[FACT]` `[UNCALIBRATED]` **물리적 검증 분리 원칙:**
  - 두 방식의 픽셀 차이가 작다는 사실만으로 실제 물리 정합을 검증했다고 판정하지 않으며, `physicallyVerified`는 기본 `false`로 유지.
  - 별도 `PhysicalReferenceResult` 구조에 실물 기준점 실측 비교 결과를 분리 기록하도록 설계.

---

## 6. Timestamp 진단 방식

- `[FACT]` **원본 타임스탬프 분리 보존:**
  - `frameTimestampNs`, `rgbTimestampNs`, `depthTimestampNs`를 각각 `CapturedField<Long>`으로 분리 수집하여 `frames.jsonl` 및 `diagnostics/timestamp_summary.json`에 기록.
- `[FACT]` **Skew 계산 항목:**
  - `rgbToDepthSkewNs = |rgbTimestampNs - depthTimestampNs|`
  - `frameToRgbSkewNs = |frameTimestampNs - rgbTimestampNs|`
  - `frameToDepthSkewNs = |frameTimestampNs - depthTimestampNs|`
  - Debug UI에서는 실시간 `RGB-Depth Skew (ms)`를 표시하고, `timestamp_summary.json`에 세션 전체 Skew 통계를 누적 저장.
- `[NOT TESTED]` 실기기 ARCore 실시간 프레임에서의 실제 Skew 분포 및 프레임 드롭률은 Galaxy 실기기 수집 후 확인 필요.

---

## 7. Pose 진단 방식

- `[FACT]` **프레임 간 Camera Pose 안정성 측정 (`DevicePoseDiagnostic`):**
  - 매 프레임 `CameraPose`의 유한성(`isFinite()`)을 검증하며 `NaN`/`Infinity` Pose는 즉시 무효 처리.
  - 유효 `TRACKING` 연속 프레임 간 `translationDeltaM` (유클리드 3D 거리), `rotationDeltaDeg` (Quaternion 내적 기반 회전각 \(2\arccos(|\mathbf{q}_1 \cdot \mathbf{q}_2|)\)), `timestampDeltaNs`를 계산.
  - `TrackingState != TRACKING`(예: `PAUSED`, `STOPPED`) 발생 시 이전 유효 Pose 체인을 끊어(`lastValidPose = null`) 복구 직후 비정상 점프를 정상 이동량으로 오기록하지 않도록 보호.
  - `arCoreSessionId` 변경 시에도 체인을 단절하여 세션 간 혼합 방지.
- `[FACT]` **재관측 World Drift (`computeReobservationWorldDriftM`):**
  - 동일 물리적 기준점 재관측 시 World 좌표 차이를 계산하되, `physicalCorrespondenceConfirmed == false`이면 정합 오차로 단정하지 않고 `null`을 반환.
- `[NOT TESTED]` 실제 Galaxy 90°/180° 이동 및 재관측 Drift / Ghosting 여부는 실기기 수집 후 확인 필요.

---

## 8. OpenCV Native 검증 결과

- `[FACT]` **기존 및 신규 Instrumentation Test 구성:**
  - 기존 `OpenCvNativeRuntimeTest.kt` 무손실 보존.
  - 신규 `DeviceOpenCvValidationTest.kt` 추가: 실제 ARM64 기기에서 `Build.MODEL`, `Build.VERSION.RELEASE`, `Build.SUPPORTED_ABIS`, `OpenCVLoader.initLocal()`, `Core.VERSION`, `Mat` 생성/해제, `GaussianBlur`, `Canny`, `findContours`, `approxPolyDP`, 20회 반복 실행, 4-Corner Detection, 실행 시간(ms), 예외/크래시 여부를 구조화 로그(`ONNODE_8D_OPENCV`)로 출력하고 검증.
- `[TEST PASS]` **Instrumentation Test 컴파일 및 APK 패키징:**
  - `:app:assembleDebugAndroidTest` 성공 (`app-debug-androidTest.apk`, `366,594` bytes, SHA-256: `6F3B9AC3C7EC3A678AD574E6431B9AD53C3C8708D7C32C612BF346D76EC95DAB`).
- `[NOT TESTED]` `[BLOCKED]` **Galaxy ARM64 실기기 실행 결과:**
  - 현재 PC에 ADB 연결된 Android 실기기 없음(`adb devices -l` 출력 비어 있음).
  - 따라서 `OpenCvNativeRuntimeTest` 및 `DeviceOpenCvValidationTest`는 **컴파일만 완료되었고 실기기 실행은 미수행** 상태임. 실기기 실행 PASS로 기록하지 않음.

---

## 9. Ground Truth 데이터 구조

- `[FACT]` **`GroundTruthBoxRecord` (`DeviceValidationModels.kt`) 및 `ground_truth.json` (`DeviceCaptureStorage`):**
  - 필드: `boxId`, `boxType`, `widthMm`, `lengthMm`, `heightMm`, `measurementMethod`, `measuredAt`, `measurementRepeatCount`, `notes`.
  - **사용자 실측 입력 전용 원칙:** 자동 생성하거나 임의 기본값으로 채우지 않으며, `hasValidUserMeasurements()`는 `widthMm > 0`, `lengthMm > 0`, `heightMm > 0`, `measurementMethod.isNotBlank()`, `measurementRepeatCount >= 1`을 모두 충족할 때만 `true` 반환. 실측값 미입력 시 정확도 비교를 수행하지 않음.
  - **축 정의 (`GroundTruthAxisConvention`):**
    - `heightMm (H)`: World +Y 수직축(중력 반대, 바닥 평면 수직 방향)
    - `widthMm (W)`: 수평 바닥면의 짧은 변 (`W <= L`)
    - `lengthMm (L)`: 수평 바닥면의 긴 변 (`L >= W`)
    - 기존 `MeasurementEngine` 및 PHASE 8-C `MultiFrameBoxGeometryEstimator`의 W/L/H 축 기준과 100% 일치.
- `[NOT TESTED]` 소형/중형/대형 실물 박스 줄자 실측값 입력 및 비교는 실기기 수집 단계에서 수행 예정.

---

## 10. 신규 Unit Test 결과

- `[TEST PASS]` **`com.onnode.depthpoc.devicevalidation.DeviceValidationHarnessTest` — 24 / 24 PASS (0 failures, 0 errors, 0 skipped, 1.968s)**

| # | 검증 항목 | 테스트 메서드 | 결과 |
|---:|---|---|---|
| 1 | Session ID 생성 및 분리 | `t01_sessionId_generationAndIsolation` | `[TEST PASS]` |
| 2 | Frame Sequence 보존 및 단조 증가 | `t02_frameSequence_preservedAndMonotonic` | `[TEST PASS]` |
| 3 | Timestamp 보존 (JSONL) | `t03_timestamps_preservedInStorageJsonl` | `[TEST PASS]` |
| 4 | RGB/Depth 해상도 보존 | `t04_resolutions_preserved` | `[TEST PASS]` |
| 5 | Row Stride 보존 | `t05_rowStride_preservedForRgbAndDepth` | `[TEST PASS]` |
| 6 | Pixel Stride 보존 | `t06_pixelStride_preservedForRgbAndDepth` | `[TEST PASS]` |
| 7 | Depth16 원본 16-bit 무손실 저장/복원 | `t07_depth16_lossless16BitStorageAndRoundTrip` | `[TEST PASS]` |
| 8 | RGB 좌표 범위 검증 | `t08_alignmentDiagnostic_validatesRgbCoordinateBounds` | `[TEST PASS]` |
| 9 | Depth 좌표 범위 검증 | `t09_alignmentDiagnostic_validatesDepthCoordinateBounds` | `[TEST PASS]` |
| 10 | Mapping 실패 처리 (비율 fallback 금지) | `t10_alignmentDiagnostic_failsCleanlyWithoutNaiveRatioFallback` | `[TEST PASS]` |
| 11 | Pose 유한성 검증 (`NaN`/`Infinity` 거부) | `t11_poseDiagnostic_rejectsNonFinitePose` | `[TEST PASS]` |
| 12 | Pose 변환 데이터 및 Delta 보존 | `t12_poseDiagnostic_preservesTransformAndDeltas` | `[TEST PASS]` |
| 13 | Tracking LOST 캡처 및 체인 분리 | `t13_trackingLost_countedAndBreaksPoseDeltaChain` | `[TEST PASS]` |
| 14 | ARCore Session 변경 거부 | `t14_arCoreSessionChange_rejected` | `[TEST PASS]` |
| 15 | Capture Stop 후 프레임 차단 | `t15_captureStop_rejectsFurtherFrames` | `[TEST PASS]` |
| 16 | ZIP Export 구조 및 덮어쓰기 방지 | `t16_zipExport_containsRequiredStructureAndRefusesOverwrite` | `[TEST PASS]` |
| 17 | SHA-256 생성·검증·변조 탐지 | `t17_sha256_verificationAndTamperDetection` | `[TEST PASS]` |
| 18 | 저장 실패 예외 안전 처리 | `t18_storageFailure_handledCleanlyWithoutCrash` | `[TEST PASS]` |
| 19 | 저장 용량 제한(`maxStorageBytes`) | `t19_storageCapacityLimit_enforced` | `[TEST PASS]` |
| 20 | `DEVICE_CAPTURED_UNVERIFIED` 태그 보존 | `t20_deviceCapturedUnverifiedTag_preservedInFrameAndManifest` | `[TEST PASS]` |
| 21 | `DEVICE_UNVERIFIED` 생산용 Multi-Frame 차단 | `t21_deviceCapturedFrame_blockedByMultiFrameValidator` | `[TEST PASS]` |
| 22 | 기존 READY 정책 불변 확인 | `t22_existingReadyPolicy_unchanged` | `[TEST PASS]` |
| 23 | 기존 Reset 및 Stale Worker 회귀 | `t23_existingResetAndStaleWorker_regression` | `[TEST PASS]` |
| 24 | 기존 MeasurementEngine Session 무효화 회귀 | `t24_existingMeasurementEngine_sessionInvalidationRegression` | `[TEST PASS]` |

---

## 11. 전체 Regression Test 결과

- `[TEST PASS]` **실행 명령:** `.\gradlew.bat :app:testDebugUnitTest --no-daemon` (JDK 17: `Microsoft\jdk-17.0.21.103-hotspot`)
- `[TEST PASS]` **전체 집계: 153 / 153 PASS (기존 129 + 신규 24, failures=0, errors=0, skipped=0)**

| 테스트 스위트 | 테스트 수 | 실패 | 오류 | 스킵 | 소요 시간 | 상태 |
|---|---:|---:|---:|---:|---:|---|
| `com.onnode.depthpoc.corner.RgbBoxCornerDetectionTest` | 12 | 0 | 0 | 0 | 1.940s | `[TEST PASS]` |
| `com.onnode.depthpoc.devicevalidation.DeviceValidationHarnessTest` | 24 | 0 | 0 | 0 | 1.968s | `[TEST PASS]` |
| `com.onnode.depthpoc.fusion.RgbdGeometryFusionTest` | 14 | 0 | 0 | 0 | 1.377s | `[TEST PASS]` |
| `com.onnode.depthpoc.fusion.RgbdHardeningAuditTest` | 18 | 0 | 0 | 0 | 0.693s | `[TEST PASS]` |
| `com.onnode.depthpoc.measure.FrameProvenanceIntegrityTest` | 10 | 0 | 0 | 0 | 0.402s | `[TEST PASS]` |
| `com.onnode.depthpoc.measure.MeasurementMathTest` | 9 | 0 | 0 | 0 | 0.204s | `[TEST PASS]` |
| `com.onnode.depthpoc.measure.MeasurementReliabilityTest` | 32 | 0 | 0 | 0 | 6.260s | `[TEST PASS]` |
| `com.onnode.depthpoc.multiframe.MultiFrameRgbdFusionTest` | 22 | 0 | 0 | 0 | 0.914s | `[TEST PASS]` |
| `com.onnode.depthpoc.ui.UserMeasurementUiTest` | 12 | 0 | 0 | 0 | 0.142s | `[TEST PASS]` |
| **합계** | **153** | **0** | **0** | **0** | **13.900s** | **`[TEST PASS]`** |

---

## 12. Instrumentation Test 결과

- `[TEST PASS]` **컴파일 & APK 빌드:** `:app:assembleDebugAndroidTest --no-daemon` **BUILD SUCCESSFUL** (`app-debug-androidTest.apk`, `366,594` bytes).
- `[NOT TESTED]` `[BLOCKED]` **실기기 실행 (`connectedDebugAndroidTest`):**
  - `adb.exe devices -l` 결과 연결된 기기 0대 (`List of devices attached` 공백).
  - 대상 테스트: `OpenCvNativeRuntimeTest`, `DeviceOpenCvValidationTest` — Galaxy ARM64 실기기 연결 후 아래 명령으로 실행 필요:
    ```bash
    adb install -r apk-output/OnNodeDepthPoC-PHASE8D-arm64-debug.apk
    adb install -r android/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
    adb shell am instrument -w -e class com.onnode.depthpoc.devicevalidation.DeviceOpenCvValidationTest,com.onnode.depthpoc.corner.OpenCvNativeRuntimeTest com.onnode.depthpoc.test/androidx.test.runner.AndroidJUnitRunner
    ```

---

## 13. APK 빌드 결과

- `[FACT]` `[TEST PASS]` **빌드 명령:** `.\gradlew.bat :app:assembleDebug :app:assembleDebugAndroidTest --no-daemon` → **BUILD SUCCESSFUL**
- `[FACT]` **기존 APK 보존 확인:** `apk-output/` 내 기존 PHASE 7-A.1 ~ PHASE 8-C APK 13종 일체 미수정/미삭제.
- `[FACT]` **신규 PHASE 8-D 산출물:**

| 파일명 | applicationId | versionCode | versionName | ABI | 크기 (bytes) | SHA-256 | 빌드 결과 |
|---|---|---:|---|---|---:|---|---|
| `apk-output/OnNodeDepthPoC-PHASE8D-arm64-debug.apk` | `com.onnode.depthpoc` | 10 | `0.9.5-phase8d` | `arm64-v8a` | `29,354,104` | `29ED93E0C7EAA0ABF2CA22E6B6C29EA7616603F7C6258A5498A7E743C7E63E24` | `[TEST PASS]` |
| `apk-output/OnNodeDepthPoC-PHASE8D-universal-debug.apk` | `com.onnode.depthpoc` | 10 | `0.9.5-phase8d` | universal (`arm64-v8a`, `armeabi-v7a`, `x86`, `x86_64`) | `143,370,428` | `61BB8D469646012DBAB93D3B6CD87468A2B5AE595E4DDB6B1A2843D22FD2EE00` | `[TEST PASS]` |
| `android/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk` | `com.onnode.depthpoc.test` | - | - | androidTest | `366,594` | `6F3B9AC3C7EC3A678AD574E6431B9AD53C3C8708D7C32C612BF346D76EC95DAB` | `[TEST PASS]` |

---

## 14. 실기기 설치 여부

- `[NOT TESTED]` `[BLOCKED]` **미설치** — 로컬 워크스테이션에 USB/ADB로 연결된 Galaxy 실기기가 감지되지 않음(`$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe devices -l` 결과 0대).

---

## 15. 실기기 실행 여부

- `[NOT TESTED]` `[BLOCKED]` **미실행** — `MainActivity`, `DeviceValidationDebugActivity`, `OpenCvNativeRuntimeTest`, `DeviceOpenCvValidationTest` 모두 실기기 미실행 상태.

---

## 16. 실제 데이터 수집 여부

- `[NOT TESTED]` `[BLOCKED]` **미수집** — Galaxy 실기기에서 수집된 실제 ARCore RGB/Depth16/Pose/Timestamp 세션 데이터(`session_<id>/`) 및 ZIP 산출물 없음. `[DEVICE CAPTURED UNVERIFIED]` 상태 데이터 0건.

---

## 17. 실기기에서 확인된 문제

- `[NOT TESTED]` 실기기 실행을 수행하지 못했으므로 실기기 런타임에서 확인된 문제 없음. (호스트 환경에서 확인된 선행 차단 요인: ADB 연결 Galaxy 실기기 부재.)

---

## 18. 미검증 항목

다음 항목은 모두 `[NOT TESTED]` / `[UNCALIBRATED]` / `[BLOCKED]` 상태이며, `docs/PHASE_8D_GALAXY_DEVICE_VALIDATION_PROTOCOL.md`에 따라 실기기 연결 후 수행해야 함:

1. `[NOT TESTED]` **Test A — Native Runtime:** Galaxy ARM64 실기기 OpenCV 4.10.0 로드, 20회 반복 파이프라인, 4-Corner Detection, Crash 여부
2. `[NOT TESTED]` `[UNCALIBRATED]` **Test B — RGB-Depth Alignment:** 실물 기준점 RGB→Depth 변환, X/Y 방향, Crop Offset, `transformCoordinates2d` vs Pinhole 픽셀 오차 및 Invalid 비율
3. `[NOT TESTED]` **Test C — Timestamp:** 실기기 RGB/Depth/Frame 타임스탬프 Skew 분포 및 프레임 누락 여부
4. `[NOT TESTED]` **Test D — Pose Stability:** 정면/측면/상단/90°/180° 이동 시 Pose 안정성, World drift 및 Ghosting 여부
5. `[NOT TESTED]` **Test E — Multi-Frame Capture:** 동일 박스 다중 시점 누적 및 이종 박스 분리 추적 여부
6. `[NOT TESTED]` `[UNCALIBRATED]` **Test F — Real Dimension Ground Truth:** 소형/중형/대형 박스 줄자 실측(각 3회 이상) 대비 기존 Depth 엔진 및 PHASE 8-C Multi-Frame 후보 비교
7. `[NOT TESTED]` **Test G — Performance:** 처리 시간, FPS, Queue/Frame Drop, 메모리, 발열, 장시간 안정성

---

## 19. 다음 단계 진입 가능 여부

- `[FACT]` **PHASE 8-D 코드 구현·회귀 검증·APK 빌드 단계:** **완료**
  - 기존 엔진·READY 정책·UI 0줄 변경 유지
  - `com.onnode.depthpoc.devicevalidation.*` + `src/debug/` 진단 진입점 + `DeviceOpenCvValidationTest` + 24개 단위 테스트 구현 및 153/153 전체 회귀 통과
  - PHASE 8-D ARM64 / Universal Debug APK 및 androidTest APK 빌드·보존 완료
- `[BLOCKED]` **실기기 검증 완료 및 다음 알고리즘 개선/통합 단계 진입 여부:** **진입 불가 (`BLOCKED`)**
  - 사유: Galaxy 실기기 설치·실행, OpenCV 실기기 테스트, 실제 ARCore Raw 데이터(RGB/Depth16/Pose/Timestamp) ZIP 수집, 실물 박스 Ground Truth 비교가 아직 수행되지 않음.
  - 필수 선행 조치:
    1. Galaxy ARM64 실기기에 `apk-output/OnNodeDepthPoC-PHASE8D-arm64-debug.apk` 설치
    2. `DeviceOpenCvValidationTest` + `OpenCvNativeRuntimeTest` 실기기 실행 및 로그 확보
    3. `DeviceValidationDebugActivity`로 `docs/PHASE_8D_GALAXY_DEVICE_VALIDATION_PROTOCOL.md` (Test A~G) 데이터 수집 및 ZIP Export
    4. 수집 데이터 및 실측 Ground Truth 검토 후 다음 PHASE 방향 결정
