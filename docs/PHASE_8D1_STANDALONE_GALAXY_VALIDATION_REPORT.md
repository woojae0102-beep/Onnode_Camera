# PHASE 8-D.1 — Standalone Galaxy Debug Launcher, On-Device Diagnostics & Offline Data Collection Report

- **Project:** `OnNode_Dual_Platform_Depth_PoC`
- **Phase:** PHASE 8-D.1 (`versionCode = 11`, `versionName = "0.9.6-phase8d1"`, `applicationId = "com.onnode.depthpoc"`)
- **Report Date:** 2026-12-11
- **Overall Status Summary:**
  - Standalone Debug Launcher / 독립 ARCore 초기화 어댑터 / OpenCV Self-Test / Full YUV(Y+U+V) + Depth16 무손실 저장 / Ground Truth 입력 / ZIP Export & Sharesheet 공유 / 179/179 테스트 / ARM64·Universal Debug APK & AndroidTest APK 빌드 / Release APK 격리 검증: `[FACT]` `[TEST PASS]` **코드 구현 및 빌드 완료**
  - Galaxy 실기기 설치 / 아이콘 실행 / 실기기 OpenCV Self-Test 및 Instrumentation Test 실행 / 실기기 ARCore Raw 데이터 수집 / Ground Truth 실측 비교: `[NOT TESTED]` `[BLOCKED]` **미수행 (USB/ADB 연결 실기기 부재 — 사용자가 APK 전달·설치 후 독립 실행 예정)**
  - 실기기 검증 등급: **`DEVICE_VERIFIED` 미부여** (`[UNCALIBRATED]`, `[BLOCKED]`)

---

## 태그 정의

- `[FACT]`: 실제 소스, Gradle 빌드 산출물 또는 명령 실행 결과로 직접 확인된 사실
- `[TEST PASS]`: 해당 테스트가 실제 실행되어 통과함
- `[DEVICE VERIFIED]`: 실제 Galaxy ARM64 기기에서 직접 실행·검증 완료
- `[DEVICE CAPTURED UNVERIFIED]`: 실제 Galaxy에서 수집되었으나 정확도·정합 검증 전 상태
- `[NOT TESTED]`: 실행하지 않음
- `[UNCALIBRATED]`: 실기기 실측 기반 보정 전 상태
- `[BLOCKED]`: 선행 조건(Galaxy 실기기 설치·실행 및 데이터 수집) 미충족

---

## 1. Git 시작/종료 상태

- `[FACT]` **시작 상태:**
  - Branch: `main`
  - HEAD: `888c1446e74f2c4602f5616457fd76445dad7c55`
  - 기존 PHASE 7-A ~ 8-D 미커밋 변경사항, `apk-output/` 내 기존 APK 15종(`OnNodeDepthPoC-debug.apk` ~ `OnNodeDepthPoC-PHASE8D-universal-debug.apk`), PHASE 8-D 테스트 153/153 보존 확인.
- `[FACT]` **종료 상태:**
  - Branch: `main`
  - HEAD: `888c1446e74f2c4602f5616457fd76445dad7c55`
  - `git reset`, `git checkout`, `git clean`, `git stash` 일체 미실행.
  - 기존 APK 15종 무손실 보존 + 신규 PHASE 8-D.1 APK 2종 추가(총 17종).

---

## 2. 기존 코드 변경 여부

- `[FACT]` **수정 금지 대상 전체 0줄 변경 확인:**
  - `MainActivity.kt`, `activity_main.xml`, `strings.xml`, `src/main/AndroidManifest.xml`: **미수정**
  - `ArCoreSessionManager.kt`, `DepthAcquisition.kt`: **미수정**
  - `MeasurementEngine.kt`, `TimestampGate.kt`, `MeasurementContract.kt`, `MeasurementResultWriter.kt`: **미수정**
  - `DimensionDisplay.kt`, `UserStatusMapper.kt`: **미수정**
  - `fusion/`, `corner/`, `multiframe/` 전체: **미수정**
  - 기존 PWA / OnNode 본 프로젝트: **미수정**
  - 기존 앱 시각 디자인, 사용자 화면, 최종 `MEASUREMENT_READY` 조건, `DEVICE_UNVERIFIED` 차단 정책 일체 무변경.
- `[FACT]` **기존 파일 중 변경된 항목:**
  - `android/app/build.gradle.kts`: 버전만 상향 (`versionCode = 10 → 11`, `versionName = "0.9.5-phase8d" → "0.9.6-phase8d1"`).
  - 기존 PHASE 8-D 진단 패키지(`devicevalidation/`) 및 `src/debug/` 파일 확장: `DeviceValidationModels.kt`, `DeviceFrameCapture.kt`, `DeviceCaptureStorage.kt`, `DeviceCaptureExporter.kt`, `src/debug/AndroidManifest.xml`, `DeviceValidationDebugActivity.kt` (기존 PHASE 8-D 호환성 100% 유지, 기존 24개 테스트 무변경 통과).

---

## 3. 신규 파일 목록

`[FACT]` PHASE 8-D.1에서 신규 생성 및 주요 확장된 파일 목록:

| 구분 | 경로 | 라인 수 | 바이트 | 역할 |
|---|---|---:|---:|---|
| 신규 (Debug Res) | `android/app/src/debug/res/xml/debug_validation_file_paths.xml` | 12 | 308 | Debug 전용 FileProvider 공유 경로(`phase8d-exports/` 등) |
| 신규 (ARCore) | `android/app/src/main/java/com/onnode/depthpoc/devicevalidation/DiagnosticArCoreController.kt` | 472 | 18,025 | 독립 ARCore 초기화/권한/중복방지/Pause·Resume·Close 컨트롤러 및 GL 렌더러 |
| 신규 (OpenCV) | `android/app/src/main/java/com/onnode/depthpoc/devicevalidation/DeviceOpenCvSelfTest.kt` | 401 | 15,235 | Galaxy 내부 12단계 OpenCV Native Self-Test (`NOT_RUN`~`UNSUPPORTED`) |
| 신규 (GT) | `android/app/src/main/java/com/onnode/depthpoc/devicevalidation/GroundTruthValidator.kt` | 99 | 3,435 | 사용자 실측 Ground Truth 검증 및 `W <= L` 정규화 |
| 신규 (Share) | `android/app/src/main/java/com/onnode/depthpoc/devicevalidation/DeviceExportShareHelper.kt` | 170 | 6,635 | FileProvider + `FLAG_GRANT_READ_URI_PERMISSION` Android Sharesheet 헬퍼 |
| 신규 (Tests) | `android/app/src/test/java/com/onnode/depthpoc/devicevalidation/StandaloneGalaxyValidationTest.kt` | 755 | 34,879 | PHASE 8-D.1 필수 26개 단위/격리/회귀 테스트 |
| 확장 (Manifest) | `android/app/src/debug/AndroidManifest.xml` | 29 | 1,411 | Debug 전용 `MAIN`/`LAUNCHER` (`OnNode Device Validation`) + `FileProvider` |
| 확장 (Debug UI) | `android/app/src/debug/java/com/onnode/depthpoc/devicevalidation/DeviceValidationDebugActivity.kt` | 633 | 27,841 | 독립 진단 화면(ARCore, OpenCV Self-Test, YUV/Depth16 캡처, GT 입력, ZIP Export/Share) |
| 확장 (Models) | `android/app/src/main/java/com/onnode/depthpoc/devicevalidation/DeviceValidationModels.kt` | 252 | 9,499 | `RawImagePlane`, `RawRgbPlaneData` Y/U/V 및 padding/buffer bounds 메타데이터 |
| 확장 (Capture) | `android/app/src/main/java/com/onnode/depthpoc/devicevalidation/DeviceFrameCapture.kt` | 304 | 12,640 | `extractRawPlane()`으로 Y/U/V 3-plane 무손실 추출 + `finally` `Image.close()` |
| 확장 (Storage) | `android/app/src/main/java/com/onnode/depthpoc/devicevalidation/DeviceCaptureStorage.kt` | 473 | 21,921 | `frame_000001_{y,u,v}.bin` 저장, 부분 파일 롤백, `writeGroundTruth()` |
| 확장 (Exporter) | `android/app/src/main/java/com/onnode/depthpoc/devicevalidation/DeviceCaptureExporter.kt` | 159 | 6,464 | `verifyExportedZip()` 무결성 검증 추가 |
| 신규 (Report) | `docs/PHASE_8D1_STANDALONE_GALAXY_VALIDATION_REPORT.md` | - | - | 본 최종 보고서 |

---

## 4. Debug Launcher 실행 방법

- `[FACT]` **ADB 없는 Standalone 실행 경로 (`src/debug/AndroidManifest.xml`):**
  1. `apk-output/OnNodeDepthPoC-PHASE8D1-arm64-debug.apk` (또는 Universal APK)를 파일 공유·메신저·드라이브 등으로 Galaxy 실기기에 전달 후 설치.
  2. Galaxy 앱 서랍(App Drawer)을 열면 기존 측정 앱(`OnNode Depth PoC`)과 별개로 **`OnNode Device Validation`** 아이콘이 독립 표시됨.
  3. **`OnNode Device Validation`** 아이콘을 탭하면 `DeviceValidationDebugActivity`가 직접 실행됨(`android:exported="true"`, `android:launchMode="singleTop"`, `ACTION_MAIN` / `CATEGORY_LAUNCHER`).
  4. 기존 `MainActivity`의 Launcher 설정·아이콘·레이아웃은 일절 변경하지 않음.
- `[NOT TESTED]` 실제 Galaxy 앱 서랍에서 아이콘 표시 및 탭 실행은 실기기 설치 후 확인 필요.

---

## 5. ARCore 독립 초기화 검증

- `[FACT]` **기존 `ArCoreSessionManager` 감사 결과 및 분리 이유:**
  - 기존 `ArCoreSessionManager.kt`는 카메라 권한 미허용 시 방어가 부족하고, `requestInstall()` 예외 처리가 `try` 바깥에 있으며, `onDrawFrame()`에서 `DepthAcquisition.acquire()`를 선행 호출해 `DeviceFrameCapture`와 동일 프레임 Depth16 이중 획득 충돌 위험이 있음.
  - 따라서 기존 `ArCoreSessionManager.kt`를 0줄 수정으로 보존하고, Debug 전용 **`DiagnosticArCoreSessionController`** + **`AndroidDiagnosticArCoreBridge`**를 신규 구현함.
- `[FACT]` `[TEST PASS]` **검증된 생명주기 및 안전 보장 (단위 테스트 t03~t09 통과):**
  - Camera Permission 사전 확인 및 거부(`PERMISSION_DENIED`) 시 Session 생성 원천 차단, 재요청(`Camera Perm` 버튼) 후 허용 시 즉시 초기화.
  - ARCore 가용성(`ArCoreApk.checkAvailability`), Google Play Services for AR 설치 요구(`requestInstall`), 미지원 기기(`ARCORE_UNSUPPORTED`) 및 Session 생성 예외(`SESSION_ERROR`) 시 크래시 없이 명확한 오류 메시지 표시.
  - `hasActiveSession()` 가드로 반복 `onResume` / Activity 재진입 시 중복 Session 생성 방지 (`createCalls == 1`).
  - `Config.DepthMode.AUTOMATIC` (미지원 시 안전하게 `DISABLED` + `depthSupported=false` 표시) 및 `Config.UpdateMode.LATEST_CAMERA_IMAGE` 설정.
  - `onPause` → `pauseSession()`, `onResume` → `resumeSession()`, `onDestroy` → `closeSession()` 안전 해제.
  - 단일 `session.update()` 경로에서 live `Frame`을 `DeviceFrameCapture.captureFromArCoreFrame()`에 직접 전달하고 `rgbImg?.close()`, `depthImg?.close()`를 `finally`에서 강제 실행.
- `[NOT TESTED]` 실제 Galaxy 하드웨어 카메라 및 Play Services for AR 런타임에서의 실동작은 실기기 테스트 필요.

---

## 6. OpenCV Self-Test 구현 결과

- `[FACT]` **Galaxy 내부 Native Self-Test (`DeviceOpenCvSelfTest`):**
  - ADB 없이 Debug 화면의 **`OpenCV Test`** 버튼으로 12개 항목을 순차 실행:
    1. `OpenCVLoader.initLocal()`
    2. `OpenCV Core Version`
    3. `Native Library Load`
    4. `Mat Create & Release`
    5. `GaussianBlur`
    6. `Canny`
    7. `findContours`
    8. `approxPolyDP`
    9. `20-Iteration Stability` (20회 반복)
    10. `4-Corner Detection` (`BoxCornerDetector` OPENCV 백엔드)
    11. `Step Timings` (단계별 및 전체 실행 시간 ms)
    12. `Exception & Crash Check`
  - 상태 코드: `NOT_RUN` (초기 상태 — 미실행 항목을 PASS로 표기하지 않음), `RUNNING`, `PASS`, `FAIL`, `UNSUPPORTED` (`UnsatisfiedLinkError` 등).
  - 출력 메타데이터: `Build.MODEL`, `Android Version`, `Supported ABIs`, `OpenCV Version`, `Native Load Result`, 단계별/전체 시간, `Exception Message`.
- `[FACT]` **Instrumentation Test와의 관계 명시:**
  - 본 기능은 앱 내부 Native Self-Test이며, 기존 `OpenCvNativeRuntimeTest` 및 `DeviceOpenCvValidationTest`를 대체하지 않고 그대로 보존함.
- `[TEST PASS]` 단위 테스트(t10, t11)로 12단계 PASS 흐름 및 `UnsatisfiedLinkError`/`FAIL`/`NOT_RUN` 분기 검증 완료.
- `[NOT TESTED]` 실제 Galaxy ARM64 기기에서의 OpenCV Self-Test 및 Instrumentation Test 실행은 미수행.

---

## 7. YUV Plane 저장 구조

- `[FACT]` `[TEST PASS]` **YUV_420_888 전체 3-Plane(Y, U, V) 무손실 저장 (`DeviceFrameCapture`, `DeviceCaptureStorage`):**
  - `extractRawPlane()`은 Android `Image.Plane.buffer`의 `duplicate()`에서 정확한 `[position, limit)` 구간을 원본 그대로 추출하고 호출자 버퍼 위치를 변경하지 않음.
  - 3개 Plane(Y, U, V)이 모두 확보되고 JPEG 변환이 없는 경우에만 `pixelFormat = "YUV_420_888_FULL_YUV"`, `rgb_full_yuv_preserved = true`로 기록:
    - `rgb/frame_000001_y.bin`
    - `rgb/frame_000001_u.bin`
    - `rgb/frame_000001_v.bin`
  - 각 Plane별로 `file`, `size_bytes`, `sha256`, `width`, `height`, `row_stride`, `pixel_stride`, `buffer_position`, `buffer_limit`, `includes_row_padding`을 `frames.jsonl`에 모두 보존.
  - 기존 PHASE 8-D Y-only 호환 경로(`rgb/frame_000001.yuv_y.bin`)도 유지하되 `rgb_full_yuv_preserved = false`로 정직하게 구분 표기.
  - 저장 도중 오류 또는 용량 상한 초과 시 생성된 부분 파일을 전부 롤백 삭제하여 불완전 파일이 정상 데이터로 취급되지 않도록 보호.
  - JPEG 변환을 원본으로 취급하지 않음.

---

## 8. Depth16 저장 구조

- `[FACT]` `[TEST PASS]` **무손실 16-bit Depth16 회귀 유지 (`DeviceFrameCapture.extractLosslessDepth16`, `DeviceCaptureStorage`):**
  - 파일 경로: `depth16/frame_000001.depth16.bin`
  - 형식: `DEPTH16_UINT16_MM_LE` (픽셀당 2바이트 Little-Endian uint16 밀리미터 원본, 8-bit 변환 금지).
  - `rowStride`, `pixelStride`, `width`, `height`, `validPixelCount`, `totalPixelCount`, `depth_sha256` 보존.
  - 동일 ARCore `Frame` 기준으로 RGB 및 Depth16을 함께 획득하며, `frameTimestampNs` / `rgbTimestampNs` / `depthTimestampNs` 및 Skew를 함께 기록.
  - 단위 테스트(t16 및 기존 PHASE 8-D t07)로 16-bit 라운드트립 무손실 검증 통과.

---

## 9. Ground Truth 입력 기능

- `[FACT]` `[TEST PASS]` **사용자 직접 입력 UI 및 검증 (`GroundTruthValidator`, `DeviceValidationDebugActivity`):**
  - Debug 화면 **`Ground Truth`** 버튼으로 AlertDialog 입력 폼 제공:
    - `Box ID`, `Box Type`, `Width (mm)`, `Length (mm)`, `Height (mm)`, `Measurement Method`, `Repeat Count`, `Notes`.
  - **검증 및 축 정규화 규칙:**
    - `W/L/H`는 유한한 양수(`> 0`)만 허용 (빈 값, 0, 음수, 문자열, NaN 거부).
    - `widthMm = min(W, L)`, `lengthMm = max(W, L)` (수평면 짧은 변 `W <= L`), `heightMm` = World `+Y` 수직축 기준.
    - `measurementMethod` 필수, `repeatCount >= 1`.
    - 자동 추정값으로 Ground Truth를 생성하지 않음.
  - 저장 경로: 세션 디렉터리 내 `ground_truth.json` (`status: "USER_PROVIDED"` + `ground_truth` 객체, 미입력 시 `status: "NOT_PROVIDED"`), 저장 시 `checksums.sha256` 자동 갱신.
  - 실측값 입력 전 정확도 비교를 수행하지 않음.

---

## 10. ZIP Export 및 공유 방법

- `[FACT]` `[TEST PASS]` **ZIP Export 무결성 검증 (`DeviceCaptureExporter`) 및 Android Sharesheet (`DeviceExportShareHelper`):**
  1. Debug 화면에서 **`Capture Stop`** → **`Export ZIP`** 선택 시 `onnode_8d_session_<sessionId>_<yyyyMMdd_HHmmss>.zip` 생성 (기존 파일 덮어쓰기 거부).
  2. ZIP 포함 내용(`session_<sessionId>/` 하위): `manifest.json`, `frames.jsonl`, `rgb/frame_*_{y,u,v}.bin`, `depth16/frame_*.depth16.bin`, `diagnostics/`(`alignment_*.json`, `pose_summary.json`, `timestamp_summary.json`), `ground_truth.json`, `checksums.sha256`.
  3. 생성 직후 `DeviceCaptureExporter.verifyExportedZip()`으로 필수 엔트리 존재 및 ZIP SHA-256 일치 여부 재검증.
  4. **`Share ZIP`** 버튼 선택 시 Debug 전용 FileProvider (`com.onnode.depthpoc.debugvalidation.fileprovider`)로 `content://` URI 발급, `Intent.FLAG_GRANT_READ_URI_PERMISSION` + `ClipData` 설정 후 `Intent.createChooser()`로 Android Sharesheet 실행.
  5. 사용자가 카카오톡, Google Drive, 파일 앱, 이메일 중 직접 선택하여 PC로 전송 가능(자동 전송/자동 업로드 없음). 공유/저장 실패 시 화면과 Toast에 오류 원인 표시.

---

## 11. 신규 테스트 결과

- `[TEST PASS]` **`com.onnode.depthpoc.devicevalidation.StandaloneGalaxyValidationTest` — 26 / 26 PASS (0 failures, 0 errors, 0 skipped, 4.665s)**

| # | 필수 검증 항목 | 테스트 메서드 | 결과 |
|---:|---|---|---|
| 1 | Debug Launcher Manifest 등록 | `t01_debugManifest_registersStandaloneLauncherAndFileProvider` | `[TEST PASS]` |
| 2 | Release APK에 Debug Activity 미포함 | `t02_releaseManifestAndMainSource_excludeDebugLauncherAndProvider` | `[TEST PASS]` |
| 3 | Debug Activity 독립 실행 경로 | `t03_independentArCoreController_initializesAndResumesSession` | `[TEST PASS]` |
| 4 | Camera Permission 거부 처리 | `t04_cameraPermissionDenied_blocksSessionUntilGranted` | `[TEST PASS]` |
| 5 | ARCore 미지원 처리 | `t05_arCoreUnsupported_handledSafelyWithoutCrash` | `[TEST PASS]` |
| 6 | ARCore Session 생성 실패 처리 | `t06_arCoreSessionCreationFailure_recordsErrorWithoutCrash` | `[TEST PASS]` |
| 7 | Session 중복 생성 방지 | `t07_duplicateSessionCreation_preventedAcrossRepeatedResumes` | `[TEST PASS]` |
| 8 | Activity Pause / Resume 처리 | `t08_activityPauseAndResume_transitionsSessionStateProperly` | `[TEST PASS]` |
| 9 | Session Close 처리 | `t09_sessionCloseOnDestroy_releasesSessionAndClearsState` | `[TEST PASS]` |
| 10 | OpenCV Native Self-Test 결과 기록 | `t10_openCvSelfTest_recordsAll12StepsAndDeviceMetadata` | `[TEST PASS]` |
| 11 | OpenCV Native 실패 처리 | `t11_openCvSelfTest_handlesNativeFailureAndUnsatisfiedLinkSafely` | `[TEST PASS]` |
| 12 | Y Plane 저장 및 복원 | `t12_yPlane_losslessStorageAndExactByteRestore` | `[TEST PASS]` |
| 13 | U Plane 저장 및 복원 | `t13_uPlane_losslessStorageAndExactByteRestore` | `[TEST PASS]` |
| 14 | V Plane 저장 및 복원 | `t14_vPlane_losslessStorageAndExactByteRestore` | `[TEST PASS]` |
| 15 | Plane별 Stride 보존 | `t15_perPlaneStridesAndPaddingMetadata_preservedInFramesJsonl` | `[TEST PASS]` |
| 16 | Depth16 무손실 저장 회귀 | `t16_depth16_lossless16BitStorageRegression` | `[TEST PASS]` |
| 17 | Ground Truth 입력 검증 | `t17_groundTruthInputValidation_enforcesPositiveValuesAndNormalizesWL` | `[TEST PASS]` |
| 18 | Ground Truth JSON 저장 | `t18_groundTruthJsonStorage_writesValidatedRecordAndRefreshesChecksums` | `[TEST PASS]` |
| 19 | ZIP Export 및 SHA-256 검증 | `t19_zipExport_containsFullYuvDepthGroundTruthAndPassesVerification` | `[TEST PASS]` |
| 20 | Sharesheet URI 접근 권한 검증 | `t20_shareHelper_setsReadUriPermissionAndHandlesErrors` | `[TEST PASS]` |
| 21 | Capture Stop 후 프레임 유입 차단 | `t21_captureStop_blocksAllSubsequentFrames` | `[TEST PASS]` |
| 22 | Session 변경 시 데이터 혼합 방지 | `t22_sessionChange_preventsCrossSessionContamination` | `[TEST PASS]` |
| 23 | Storage Limit 초과 처리 | `t23_storageLimitExceeded_blocksWriteWithoutPartialFiles` | `[TEST PASS]` |
| 24 | 기존 DEVICE_UNVERIFIED 차단 유지 | `t24_deviceUnverified_blockingPolicyRemainsEnforced` | `[TEST PASS]` |
| 25 | 기존 READY 정책 회귀 | `t25_existingReadyPolicy_remainsUnchanged` | `[TEST PASS]` |
| 26 | Reset 및 Stale Worker 회귀 | `t26_resetAndStaleWorker_regression` | `[TEST PASS]` |

---

## 12. 전체 Regression Test 결과

- `[TEST PASS]` **실행 명령:** `.\gradlew.bat :app:testDebugUnitTest --no-daemon` (JDK 17: `Microsoft\jdk-17.0.21.103-hotspot`)
- `[TEST PASS]` **전체 집계: 179 / 179 PASS (기존 153 + 신규 26, failures=0, errors=0, skipped=0)**

| 테스트 스위트 | 테스트 수 | 실패 | 오류 | 스킵 | 소요 시간 | 상태 |
|---|---:|---:|---:|---:|---:|---|
| `com.onnode.depthpoc.corner.RgbBoxCornerDetectionTest` | 12 | 0 | 0 | 0 | 6.329s | `[TEST PASS]` |
| `com.onnode.depthpoc.devicevalidation.DeviceValidationHarnessTest` | 24 | 0 | 0 | 0 | 1.818s | `[TEST PASS]` |
| `com.onnode.depthpoc.devicevalidation.StandaloneGalaxyValidationTest` | 26 | 0 | 0 | 0 | 4.665s | `[TEST PASS]` |
| `com.onnode.depthpoc.fusion.RgbdGeometryFusionTest` | 14 | 0 | 0 | 0 | 2.666s | `[TEST PASS]` |
| `com.onnode.depthpoc.fusion.RgbdHardeningAuditTest` | 18 | 0 | 0 | 0 | 1.673s | `[TEST PASS]` |
| `com.onnode.depthpoc.measure.FrameProvenanceIntegrityTest` | 10 | 0 | 0 | 0 | 0.836s | `[TEST PASS]` |
| `com.onnode.depthpoc.measure.MeasurementMathTest` | 9 | 0 | 0 | 0 | 0.213s | `[TEST PASS]` |
| `com.onnode.depthpoc.measure.MeasurementReliabilityTest` | 32 | 0 | 0 | 0 | 11.178s | `[TEST PASS]` |
| `com.onnode.depthpoc.multiframe.MultiFrameRgbdFusionTest` | 22 | 0 | 0 | 0 | 1.774s | `[TEST PASS]` |
| `com.onnode.depthpoc.ui.UserMeasurementUiTest` | 12 | 0 | 0 | 0 | 0.318s | `[TEST PASS]` |
| **합계** | **179** | **0** | **0** | **0** | **31.470s** | **`[TEST PASS]`** |

- **Instrumentation Test 분리 기록:**
  - `[TEST PASS]` 컴파일 및 APK 빌드 (`:app:assembleDebugAndroidTest`): 성공 (`app-debug-androidTest.apk`, `366,594` bytes).
  - `[NOT TESTED]` 실기기 실행 (`connectedDebugAndroidTest`): ADB 연결 기기 0대.

---

## 13. APK 빌드 결과

- `[FACT]` `[TEST PASS]` **빌드 명령:** `.\gradlew.bat :app:assembleDebug :app:assembleDebugAndroidTest --no-daemon` → **BUILD SUCCESSFUL**
- `[FACT]` **기존 APK 보존:** `apk-output/` 내 기존 15종 APK 일체 미수정/미삭제.
- `[FACT]` **신규 PHASE 8-D.1 산출물:**

| 파일명 | applicationId | versionCode | versionName | ABI | 크기 (bytes) | SHA-256 | 상태 |
|---|---|---:|---|---|---:|---|---|
| `apk-output/OnNodeDepthPoC-PHASE8D1-arm64-debug.apk` | `com.onnode.depthpoc` | 11 | `0.9.6-phase8d1` | `arm64-v8a` | `29,436,427` | `A73BDA1A382201ADFF134C0BFFCBF2893193389CA2776FDAD3B8A394AB1A413C` | `[TEST PASS]` |
| `apk-output/OnNodeDepthPoC-PHASE8D1-universal-debug.apk` | `com.onnode.depthpoc` | 11 | `0.9.6-phase8d1` | universal (`arm64-v8a`, `armeabi-v7a`, `x86`, `x86_64`) | `143,452,751` | `7D2C5B9DE0CF14E29D08BFE6A95634C379E8F659A0E35A5AAAD0389BCD3D9247` | `[TEST PASS]` |
| `android/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk` | `com.onnode.depthpoc.test` | - | - | androidTest | `366,594` | `6F3B9AC3C7EC3A678AD574E6431B9AD53C3C8708D7C32C612BF346D76EC95DAB` | `[TEST PASS]` |

---

## 14. Release APK 격리 검증

- `[FACT]` `[TEST PASS]` Gradle `:app:processReleaseMainManifest` 및 `:app:processDebugMainManifest` 실제 병합 결과(Merged Manifest) 직접 비교 검증 완료:

| 검증 항목 | Merged Debug Manifest | Merged Release Manifest | 판정 |
|---|---:|---:|---|
| `DeviceValidationDebugActivity` 포함 여부 | `True` | **`False`** | `[TEST PASS]` |
| `OnNode Device Validation` Launcher 라벨 포함 여부 | `True` | **`False`** | `[TEST PASS]` |
| `debugvalidation.fileprovider` 포함 여부 | `True` | **`False`** | `[TEST PASS]` |
| 기존 `MainActivity` 포함 여부 | `True` | `True` | `[TEST PASS]` |

- `[FACT]` 또한 `DeviceValidationDebugActivity.kt`와 `debug_validation_file_paths.xml`은 `src/debug/` 소스셋에만 존재하여 Release 빌드 컴파일·리소스 패키징에서 원천 배제됨.

---

## 15. Galaxy 실기기 실행 여부

- `[NOT TESTED]` `[BLOCKED]` **미실행** — 로컬 PC에 ADB 연결된 Galaxy 기기 없음(`adb.exe devices -l` 출력 공백). 실기기 APK 설치, 앱 서랍 `OnNode Device Validation` 아이콘 확인 및 실행은 사용자가 실기기에 `OnNodeDepthPoC-PHASE8D1-arm64-debug.apk`를 전달·설치한 뒤 수행해야 함.

---

## 16. 실제 데이터 수집 여부

- `[NOT TESTED]` `[BLOCKED]` **미수집** — Galaxy 실기기에서 생성된 `session_<id>/` 데이터 및 Export ZIP 없음 (`[DEVICE CAPTURED UNVERIFIED]` 데이터 0건).

---

## 17. 미검증 항목

1. `[NOT TESTED]` Galaxy 실기기에서 `OnNodeDepthPoC-PHASE8D1-arm64-debug.apk` 설치 및 앱 서랍 `OnNode Device Validation` 별도 아이콘 표시·독립 실행
2. `[NOT TESTED]` Galaxy 실기기 카메라 권한 허용/거부/재요청 및 독립 ARCore `Session` 초기화·`DepthMode.AUTOMATIC`·Pause/Resume/백그라운드 복귀
3. `[NOT TESTED]` Galaxy ARM64 실기기에서 앱 내부 `OpenCV Self-Test` 12단계 실행 및(ADB 연결 시) `OpenCvNativeRuntimeTest` / `DeviceOpenCvValidationTest` 실행
4. `[NOT TESTED]` 실기기 ARCore 실시간 프레임에서 Y/U/V 3-Plane + Depth16 무손실 캡처, RGB-Depth Skew, Alignment/Pose 진단 로그 수집
5. `[NOT TESTED]` `[UNCALIBRATED]` 실물 박스 줄자 실측 Ground Truth 입력 및 기존 Depth 엔진 / PHASE 8-C Multi-Frame 비교
6. `[NOT TESTED]` ZIP Export 후 Android Sharesheet(카카오톡/Google Drive/파일 앱/이메일)를 통한 실제 외부 공유 및 PC 수신 검증

---

## 18. 다음 단계 진입 가능 여부

- `[FACT]` **PHASE 8-D.1 코드 구현·단위/회귀 테스트(179/179)·Release 격리 검증·APK 빌드:** **완료**
  - USB/ADB 없이 Galaxy에 설치하여 앱 아이콘으로 바로 실행하고 OpenCV Self-Test, ARCore Raw(Y/U/V + Depth16 + Pose + Timestamp) 캡처, Ground Truth 입력, ZIP Export 및 Android Sharesheet 공유까지 수행할 수 있는 실행 환경이 완성됨.
- `[BLOCKED]` **실기기 검증 완료 및 다음 알고리즘 개선/보정/통합 단계 진입 여부:** **진입 불가 (`BLOCKED`)**
  - 필수 선행 조치:
    1. `apk-output/OnNodeDepthPoC-PHASE8D1-arm64-debug.apk`를 Galaxy 실기기에 전달·설치
    2. 앱 서랍에서 **`OnNode Device Validation`** 아이콘 실행
    3. **`OpenCV Test`** 실행 결과 확인 및 캡처(Test A~G 프로토콜 수행)
    4. 실물 박스 줄자 측정값을 **`Ground Truth`**에 입력
    5. **`Export ZIP`** → **`Share ZIP`**으로 PC에 수집 ZIP 전달 후 실기기 데이터 검토를 바탕으로 다음 PHASE 결정
