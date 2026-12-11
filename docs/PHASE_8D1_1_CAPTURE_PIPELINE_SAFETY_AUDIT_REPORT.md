# PHASE 8-D.1.1 — Capture Pipeline, Threading, Memory & Lifecycle Safety Audit Report

- **Project:** `OnNode_Dual_Platform_Depth_PoC`
- **Phase:** PHASE 8-D.1.1 (Safety Audit & Minimal Hardening)
- **Version:** `versionCode = 12`, `versionName = "0.9.7-phase8d1.1"` (`applicationId = "com.onnode.depthpoc"`) — P0/P1 실결함 수정으로 새 APK 생성
- **Report Date:** 2026-12-11
- **Overall Status Summary:**
  - 소스 코드 감사(Audit A~G) / P0·P1 결함 최소 수정 / 전체 199/199 Unit & Regression Tests / PHASE 8-D.1.1 ARM64·Universal·AndroidTest APK 빌드: `[CODE AUDITED]` `[FACT]` `[TEST PASS]` **완료**
  - Galaxy 실기기 설치 / 실행 / Raw 데이터 수집 / Sharesheet 외부 앱 수신: `[NOT TESTED]` `[BLOCKED]` **미수행 (USB/ADB 연결 기기 0대)**
  - 실기기 검증 등급: **`DEVICE_VERIFIED` 미부여** (`[UNCALIBRATED]`, `[BLOCKED]`)

---

## 태그 정의

- `[FACT]`: 실제 소스, Gradle 빌드 산출물 또는 실행 명령 출력으로 직접 확인
- `[TEST PASS]`: 해당 테스트가 실제 실행되어 통과함
- `[CODE AUDITED]`: 실제 소스 코드 호출 관계와 동시성/경계 조건을 직접 추적 감사함
- `[DEVICE VERIFIED]`: 실제 Galaxy 실기기에서 직접 검증 완료
- `[NOT TESTED]`: 실행하지 않음
- `[UNCALIBRATED]`: 실기기 실측 기반 보정 전 상태
- `[BLOCKED]`: 선행 조건(Galaxy 실기기 설치·실행) 미충족

---

## 1. Git 시작/종료 상태

- `[FACT]` **시작 상태:** Branch `main`, HEAD `888c1446e74f2c4602f5616457fd76445dad7c55`, 기존 PHASE 7-A ~ 8-D.1 미커밋 작업 트리 및 `apk-output/` 내 기존 APK 17종 보존.
- `[FACT]` **종료 상태:** Branch `main`, HEAD `888c1446e74f2c4602f5616457fd76445dad7c55`. `git reset`, `git checkout`, `git clean`, `git stash` 미실행. 기존 APK 17종 무손실 보존 + 신규 PHASE 8-D.1.1 APK 2종 추가(총 19종).
- `[FACT]` **보호 대상 파일 0줄 변경 확인:** `MeasurementEngine.kt`, `TimestampGate.kt`, `MeasurementContract.kt`, `DepthAcquisition.kt`, `MeasurementResultWriter.kt`, `ArCoreSessionManager.kt`, `MainActivity.kt`, `activity_main.xml`, `strings.xml`, `src/main/AndroidManifest.xml`, `DimensionDisplay.kt`, `UserStatusMapper.kt`, `fusion/`, `corner/`, `multiframe/`, PWA 전체 미수정.

---

## 2. 감사 대상 파일

`[CODE AUDITED]` 실제 소스를 직접 읽고 호출 그래프와 스레드 경계를 추적한 파일 전체:

1. `android/app/src/main/java/com/onnode/depthpoc/devicevalidation/DiagnosticArCoreController.kt`
2. `android/app/src/debug/java/com/onnode/depthpoc/devicevalidation/DeviceValidationDebugActivity.kt`
3. `android/app/src/main/java/com/onnode/depthpoc/devicevalidation/DeviceFrameCapture.kt`
4. `android/app/src/main/java/com/onnode/depthpoc/devicevalidation/DeviceCaptureStorage.kt`
5. `android/app/src/main/java/com/onnode/depthpoc/devicevalidation/DeviceCaptureExporter.kt`
6. `android/app/src/main/java/com/onnode/depthpoc/devicevalidation/DeviceOpenCvSelfTest.kt`
7. `android/app/src/main/java/com/onnode/depthpoc/devicevalidation/DeviceExportShareHelper.kt`
8. `android/app/src/main/java/com/onnode/depthpoc/devicevalidation/DeviceValidationSession.kt`
9. `android/app/src/main/java/com/onnode/depthpoc/devicevalidation/DeviceValidationModels.kt`
10. `android/app/src/main/java/com/onnode/depthpoc/devicevalidation/DeviceRgbDepthAlignmentDiagnostic.kt`
11. `android/app/src/main/java/com/onnode/depthpoc/devicevalidation/DevicePoseDiagnostic.kt`
12. `android/app/build.gradle.kts` / `android/app/src/debug/AndroidManifest.xml` / `android/app/src/debug/res/xml/debug_validation_file_paths.xml`
13. (신규 추가) `android/app/src/main/java/com/onnode/depthpoc/devicevalidation/DiagnosticCapturePipeline.kt`

---

## 3. Thread별 작업 구조

`[CODE AUDITED]` `[FACT]` PHASE 8-D.1.1 수정 후 전체 11개 핵심 작업의 실행 스레드 및 소유권:

| # | 작업 항목 | 실행 스레드 | 호출 경로 | 비고 |
|---:|---|---|---|---|
| 1 | `session.update()` | GL Rendering Thread (`GLThread`) | `AndroidDiagnosticArCoreBridge.onDrawFrame()` | 단일 경로 1회 호출 |
| 2 | RGB `acquireCameraImage()` | GL Rendering Thread (`GLThread`) | `DeviceFrameCapture.captureFromArCoreFrame()` | `finally`에서 즉시 `rgbImg?.close()` |
| 3 | Depth16 `acquireDepthImage16Bits()` | GL Rendering Thread (`GLThread`) | `DeviceFrameCapture.captureFromArCoreFrame()` | `finally`에서 즉시 `depthImg?.close()` |
| 4 | Y/U/V Buffer 복사 | GL Rendering Thread (`GLThread`) | `DeviceFrameCapture.extractRawPlane()` | `Image.close()` 이전에 새 `ByteArray`로 deep-copy 완료 |
| 5 | Depth16 Buffer 복사 | GL Rendering Thread (`GLThread`) | `DeviceFrameCapture.extractLosslessDepth16()` | `Image.close()` 이전에 새 Little-Endian `ByteArray`로 deep-copy 완료 |
| 6 | Timestamp 및 Pose 추출 | GL Rendering Thread (`GLThread`) | `DeviceFrameCapture.captureFromArCoreFrame()` | 동일 `Frame`에서 불변 데이터 모델(`CapturedDeviceFrame`) 생성 |
| 7 | JSONL 생성 | Storage Worker (`phase8d-storage-worker`) | `DiagnosticCapturePipeline` → `DeviceCaptureStorage.writeFrame()` | GL 스레드 완전 분리 |
| 8 | Raw 파일 저장 (Y/U/V + Depth16) | Storage Worker (`phase8d-storage-worker`) | `DiagnosticCapturePipeline` → `DeviceCaptureStorage.writeFrame()` | GL 스레드 완전 분리, 실패 시 부분 파일 롤백 |
| 9 | SHA-256 계산 | Storage Worker / Control Worker | `writeFrame()` (프레임별), `finalizeSession()` (`checksums.sha256`), `exportSessionToZip()` | GL 스레드에서 0회 실행 |
| 10 | ZIP 생성 | Control Worker (`phase8d-control-worker`) | `DeviceCaptureExporter.exportSessionToZip()` | 8 KB 스트리밍, UI/GL 스레드 블로킹 없음 |
| 11 | ZIP 검증 | Control Worker (`phase8d-control-worker`) | `DeviceCaptureExporter.verifyExportedZip()` | 외부 ZIP SHA-256 + 내부 모든 파일 스트림 SHA-256 검증 |

---

## 4. GL Thread blocking 여부

- `[CODE AUDITED]` `[TEST PASS]`
  - **파일 저장 / JSONL / SHA-256 / Alignment / Pose 기록:** GL 스레드에서 **전혀 실행되지 않음** (`t01_glThreadAndStorageWorker_strictlySeparated`로 스레드 분리 검증 완료).
  - **Image.close() 순서 보장:** `DeviceFrameCapture.captureFromArCoreFrame()`은 RGB 및 Depth16 원본 바이트를 독립된 `ByteArray`로 복사한 뒤 `finally` 블록에서 즉시 `Image.close()`를 호출하며, `CapturedDeviceFrame`은 `android.media.Image`나 네이티브 `ByteBuffer` 참조를 절대 보유하지 않음 (`t02`, `t03` 검증).
  - **GL 스레드 부하 수준:** 약 5 fps(`frameThrottle < 6`) 간격으로만 CPU 메모리 복사(~0.7~1.8 MB/프레임, LPDDR5 기준 < 2 ms) 후 non-blocking Bounded Queue에 `submitFrame()`하고 즉시 반환.
  - **남아 있는 주의점:** `[NOT TESTED]` 실기기에서 고해상도(예: 1920×1080) CPU 카메라 이미지가 선택될 경우의 실제 GL 프레임 드롭률은 Galaxy 실기기에서 측정 필요.

---

## 5. Worker Queue 구조

- `[CODE AUDITED]` `[TEST PASS]` 신규 도입된 **`DiagnosticCapturePipeline`** (`DiagnosticCapturePipeline.kt`):
  - **Queue 종류 및 최대 크기:** `ArrayBlockingQueue<Runnable>(maxQueueCapacity = 4)` (고정 유한 상한, 무제한 `LinkedBlockingQueue` 제거).
  - **Worker 동시 실행 개수:** Frame Storage Worker **1개** (`phase8d-storage-worker`, 순차 기록 보장) + Control Worker **1개** (`phase8d-control-worker`, `stopAndFinalize` / `writeGroundTruth` / `exportZip`이 Frame Queue 백프레셔에 막히지 않도록 분리).
  - **Queue 초과 시 동작:** `ThreadPoolExecutor.AbortPolicy()` → 즉시 `RejectedExecutionException` 포착 → 메모리 적체 없이 프레임 드롭 후 **`droppedQueueFullCount`** 명시적 증가.
  - **드롭 가시성:** `manifest.json`, `diagnostics/timestamp_summary.json`, Debug 화면에 `dropped_queue_full_count`, `dropped_stale_or_stopped_count`, `droppedMaxFramesReached`를 숨기지 않고 기록 (`t04`, `t05`).
  - **프레임 혼합 방지:** 한 프레임 단위로 `CapturedDeviceFrame` 전체를 drop하므로 서로 다른 프레임의 RGB와 Depth가 절대 섞이지 않음.
  - **재시도 정책:** `storage.writeFrame()` 실패 시 **자동 재시도 없음** → 재시도에 의한 중복 저장 원천 차단, 즉시 캡처 중단 및 세션 `FAILED` 전환 (`t12`, `t20`).
  - **Generation Fence:** `beginSession`, `stopAndFinalize`, `resetAndInvalidate`, `shutdownAndAwait` 시 `generationSeq.incrementAndGet()` → 이전 세대 또는 Stop 이후의 모든 작업 즉시 무효화 (`t06`, `t07`, `t08`, `t15`).

---

## 6. 메모리 및 저장 용량 분석

- `[CODE AUDITED]` `[FACT]` **Y/U/V + Depth16 동시 저장 시 해상도·Stride별 프레임당 예상 용량 계산**
  - 공식:
    - Y Plane: \((H_Y - 1)\cdot \text{rowStride}_Y + (W_Y - 1)\cdot \text{pixelStride}_Y + 1\) (통상 `pixelStride=1`, 64-byte 정렬 패딩 반영)
    - U / V Plane (4:2:0, \(W_C = \lceil W/2 \rceil, H_C = \lceil H/2 \rceil\)): Android Galaxy 계열은 통상 **semi-planar(`pixelStride = 2`, `rowStride ≈ W` 또는 64-byte 정렬)** 이므로 U 버퍼와 V 버퍼가 각각 약 \(\approx W \cdot H / 2\) 바이트를 차지(U+V 합산 약 \(W \cdot H\) 바이트 — 순수 planar `pixelStride=1` 대비 2배!).
    - Depth16 (16-bit LE packed): \(W_D \cdot H_D \cdot 2\) 바이트.
    - 메타데이터(JSONL + Alignment JSON): 프레임당 약 `~6 KB`.

| 시나리오 (RGB / Depth16) | Y Plane (rowStride/pxStride) | U Plane (rowStride/pxStride) | V Plane (rowStride/pxStride) | Depth16 (2B/px) | 프레임당 합계 (raw + meta) | 5 fps × 30초 (150프레임) | 최대 300프레임 |
|---|---|---|---|---:|---:|---:|---:|
| **VGA 640×480 / 160×120** (planar `px=1`) | 307,200 B (`640/1`) | 76,800 B (`320/1`) | 76,800 B (`320/1`) | 38,400 B | **~505 KB** | **~74 MB** | **~148 MB** |
| **VGA 640×480 / 160×120** (Galaxy semi-planar `px=2`) | 307,200 B (`640/1`) | 153,599 B (`640/2`) | 153,599 B (`640/2`) | 38,400 B | **~659 KB** | **~97 MB** | **~193 MB** |
| **HD 1280×720 / 240×180** (semi-planar `px=2`) | 921,600 B (`1280/1`) | 460,799 B (`1280/2`) | 460,799 B (`1280/2`) | 86,400 B | **~1.94 MB** | **~291 MB** *(200 MB 상한에서 안전 중단: ~103프레임)* | *(상한 차단)* |
| **FHD 1920×1080 / 320×240** (semi-planar `px=2`, 64B pad) | 2,073,600 B (`1920/1`) | 1,036,799 B (`1920/2`) | 1,036,799 B (`1920/2`) | 153,600 B | **~4.31 MB** | **~646 MB** *(200 MB 상한에서 안전 중단: ~46프레임)* | *(상한 차단)* |

- `[FACT]` **RAM 상주 최대치 (Bounded Queue = 4 + 처리 중 1 = 최대 5프레임 동시 상주):**
  - VGA semi-planar: `5 × 0.66 MB ≈ 3.3 MB`
  - HD semi-planar: `5 × 1.94 MB ≈ 9.7 MB`
  - FHD semi-planar: `5 × 4.31 MB ≈ 21.5 MB`
  - **결론:** 메모리 무제한 증가 불가. 디스크 상한(`maxStorageBytes = 200 MB`) 및 프레임 상한(`maxCapturedFrames = 300`) 이중 가드로 디스크 폭주도 원천 차단 (`t17`, `t20`).

---

## 7. Y/U/V 데이터 무결성

- `[CODE AUDITED]` `[TEST PASS]` (`DeviceFrameCapture.extractRawPlane`, `DeviceValidationModels.RawImagePlane`, `DeviceCaptureStorage.writeFrame`)
  - **Buffer bounds & 호출자 무변경:** `source.duplicate()`로 `position`, `limit`, `remaining = limit - position`을 추출하며 호출자 `ByteBuffer`의 `position`/`limit`는 절대 변경하지 않음 (`t02`).
  - **마지막 행 유효 바이트 범위(Android YUV_420_888 규격):**
    - `lastRowValidSpan = (planeWidth - 1) * pixelStride + 1`
    - `minRequiredBytes = (planeHeight - 1) * rowStride + lastRowValidSpan`
    - 마지막 행 끝의 padding이 생략되어 `remaining == minRequiredBytes`인 정상 Android 버퍼를 정확히 허용하고, `remaining < minRequiredBytes` 또는 `remaining == 0` 또는 `rowStride < lastRowValidSpan` (when `height > 1`)인 비정상 버퍼는 즉시 `IllegalArgumentException`으로 거부 (`t09`, `t10`).
  - **Padding 처리 정책 (명시화):**
    - 저장 파일(`rgb/frame_XXXXXX_{y,u,v}.bin`)은 Android `Image.Plane.buffer`의 `[position, limit)` 구간 **원본 바이트 그대로**(Row Padding 및 `pixelStride=2` 인터리브 포함) 무손실 저장함.
    - 오프라인 복원 시 `frames.jsonl`의 `rgb_planes.{y,u,v}`에 기록된 `width`, `height`, `row_stride`, `pixel_stride`, `buffer_position`, `buffer_limit`, `buffer_remaining`, `min_required_bytes`, `includes_row_padding`을 이용해 픽셀 `(x, y)`를 정확히 `offset = y * row_stride + x * pixel_stride`로 인덱싱하여 복원 가능.
  - **`rgb_full_yuv_preserved = true` 엄격 조건:** Y, U, V 3개 Plane 모두 `isValidForReconstruction == true`이고 `convertedFromYuv == false`이며 3개 파일 및 SHA-256 저장이 모두 성공한 경우에만 `true` 기록. U/V 누락 또는 중간 저장 실패 시 부분 파일 전부 롤백 삭제 (`t10`, `t12`).

---

## 8. Depth16 데이터 무결성

- `[CODE AUDITED]` `[TEST PASS]` (`DeviceFrameCapture.extractLosslessDepth16`, `DeviceValidationModels.RawDepth16Data`)
  - **P0 결함 수정 완료:** 기존 `dup.getShort(y * rowStride + x * pixelStride)`가 `dup.position()`을 무시하던 버그를 **`basePos = dup.position()` 가산 + `rowStride >= (width - 1) * pixelStride + 2` + `lim >= basePos + (height - 1) * rowStride + minRowSpan` 경계 검증**으로 수정 (`t11`).
  - **원본 vs 파생 분석 데이터 분리:**
    - 저장 파일(`depth16/frame_XXXXXX.depth16.bin`)은 픽셀당 2바이트 Little-Endian **원본 16-bit word 그대로** 무손실 보존 (8-bit 축소 변환 절대 금지).
    - `RawDepth16Data`에서 `readRawUint16At(u, v)`(원본 16-bit word), `readDepthMm13BitAt(u, v)`(하위 13비트 깊이 `0x1FFF`), `readConfidence3BitAt(u, v)`(상위 3비트 신뢰도 `>>> 13`)를 명시적으로 분리.
    - `validPixelCount`도 상위 3비트 신뢰도만 0이 아닌 픽셀을 오카운트하지 않도록 `(rawWord and 0x1FFF) > 0` 기준으로 교정.
  - 기존 생산용 `DepthAcquisition.kt` 0줄 변경.

---

## 9. ARCore Session Lifecycle

- `[CODE AUDITED]` `[TEST PASS]` (JVM Unit Test 검증) / `[NOT TESTED]` (실기기 미검증)
  - **단일 소유권:** `DeviceValidationDebugActivity`만 `DiagnosticArCoreSessionController` + `AndroidDiagnosticArCoreBridge`를 소유(생산용 `MainActivity`/`ArCoreSessionManager`와 완전 분리, 동시 활성 Diagnostic Session 최대 1개).
  - **17개 시나리오 점검 요약:**
    - 최초 실행 / 권한 허용·거부·재요청 / ARCore 설치 필요 / 미지원 / Session 생성 실패 / 중복 생성 방지 / Pause·Resume / Destroy Close: **UNIT TEST VERIFIED** (`StandaloneGalaxyValidationTest` t03~t09).
    - 백그라운드 전환 시 활성 캡처 중이라면 `onPause()`에서 `stopCaptureSession()`을 호출해 타임스탬프 점프 프레임 혼합 및 미종료 세션 방지 (코드 반영 완료, 실기기 전환 동작은 **DEVICE NOT TESTED**).
    - Tracking `LOST`: `DeviceValidationSession`이 `trackingLostFrameCount` 카운트, `DevicePoseDiagnostic`이 이전 Pose 체인 단절 (`lastValidPose = null`).
    - 새 Session 생성 시 `DiagnosticCapturePipeline.beginSession()`이 `generationSeq`를 증가시키고 `arCoreSessionId` 불일치 프레임 차단 (`t07`, `t08`).
    - 모든 `Image`는 `DeviceFrameCapture`의 `try / finally`에서 예외 경로 포함 100% `close()`.

---

## 10. Activity Lifecycle

- `[CODE AUDITED]` `[TEST PASS]` (Worker/Pipeline 계층) / `[NOT TESTED]` (실제 Android OS Activity 재생성/회전)
  - `DeviceValidationDebugActivity`는 `android:screenOrientation="portrait"`, `android:configChanges="orientation|screenSize|keyboardHidden"`, `android:launchMode="singleTop"`으로 불필요한 재생성을 억제.
  - `onPause()`: 진행 중 캡처가 있으면 안전하게 `stopCaptureSession()` 트리거 후 `glSurface.onPause()`, `arController.onPause()`.
  - `onDestroy()`: `activityDestroyed = true` 설정 → `mainHandler.removeCallbacksAndMessages(null)` → `arController.onDestroy()` → **`capturePipeline.shutdownAndAwait(1500L)`** (진행 중 단일 디스크 쓰기 완료 후 정리, 기존 `shutdownNow()` 인터럽트에 의한 부분 파일 위험 제거) → `testExecutor` 정상 종료.
  - 모든 백그라운드 콜백의 `runOnUiThread` 내부에 `if (isFinishing || isDestroyed) return@runOnUiThread` 가드 추가.

---

## 11. OpenCV Self-Test 안정성

- `[CODE AUDITED]` `[TEST PASS]` (`DeviceOpenCvSelfTest.kt`)
  - **초기화 순서 및 중복 호출:** `OpenCvRuntime.ensureInitialized()`가 `synchronized` idempotent 초기화 보장.
  - **P1 수정 (예외 시 Mat 해제 100% 보장):** `runMatCreateAndRelease`, `runGaussianBlur`, `runCanny`, `runFindContours`, `runApproxPolyDp`에서 모든 `Mat` / `MatOfPoint2f` 할당을 `try { ... } finally { ...?.release() }` 내부로 이동하여 중간 생성 실패 시에도 네이티브 메모리 누수 0 보장 (`t16`).
  - **P1 수정 (표현 정직성):** 12번 단계를 `"In-Process Runtime Exception Check"`로 정정하고 `"in-process Java/JNI check only; does NOT prove native SIGSEGV immunity or box accuracy"`를 명시. 프로세스 크래시 검증이나 실물 박스 코너 검출 정확도 PASS로 오해되지 않도록 분리.
  - **Activity 종료 중 실행 안전:** `activityDestroyed` 및 `isFinishing || isDestroyed` 가드로 종료된 Activity UI 참조 방지.
  - `[NOT TESTED]` 실기기 ARM64 20회 반복 시 네이티브 RSS 메모리 추이는 Galaxy 실기기에서 확인 필요.

---

## 12. ZIP 및 Sharesheet 안정성

- `[CODE AUDITED]` `[TEST PASS]` (`DeviceCaptureExporter.kt`, `DeviceExportShareHelper.kt`)
  - **메모리 효율:** `ZipOutputStream` + `BufferedInputStream` 고정 `8 KB` 버퍼 스트리밍(대용량 세션도 RAM 급증 없음).
  - **P1 수정 (외부 ZIP SHA-256 vs 내부 파일 SHA-256 명확 분리 및 전수 검증):**
    - `verifyExportedZip()`이 **① 외부 `.zip` 파일 자체 SHA-256**과 **② ZIP 내부 `checksums.sha256`에 등재된 모든 파일의 ZIP 스트림 SHA-256**을 각각 독립 검증하며, 누락 파일·중복 엔트리·변조 파일을 모두 검출 (`t13`, `t14`).
  - **덮어쓰기 방지 & 부분 ZIP 정리:** 기존 파일 존재 시 `FILE_EXISTS` 거부, I/O 또는 용량 초과 시 부분 ZIP 즉시 `delete()`.
  - **FileProvider & Sharesheet:** `content://com.onnode.depthpoc.debugvalidation.fileprovider/...` + `FLAG_GRANT_READ_URI_PERMISSION` + `ClipData.newRawUri` + `Intent.createChooser` (자동 업로드 없음). Export 파일은 영구 앱 외부 저장소(`phase8d-exports/`)에 보관되어 Sharesheet 종료 후에도 삭제되지 않고 사용자가 재공유 가능.
  - `[NOT TESTED]` 실제 Galaxy에서 카카오톡·Google Drive·파일 앱·이메일 수신 동작은 실기기 테스트 필요.

---

## 13. 발견된 P0 / P1 / P2 / P3 문제

`[CODE AUDITED]` `[FACT]`

| 등급 | ID | 위치 | 발견된 문제 | 조치 상태 |
|---|---|---|---|---|
| **P0** | P0-1 | `DeviceFrameCapture.kt` (`extractLosslessDepth16`) | `ByteBuffer.position()` 미반영(`getShort(rowOff + ...)` 0-기준 절대 인덱스), `rowStride`/버퍼 경계 미검증, `validPixelCount`에 상위 3-bit 신뢰도 혼입 | **수정 완료** (`basePos` 가산, stride/limit 엄격 검증, 13-bit 깊이/3-bit 신뢰도 분리 헬퍼 추가) |
| **P0** | P0-2 | `DeviceValidationDebugActivity.kt` | 무제한 `Executors.newSingleThreadExecutor()`, Generation Token 부재로 Stop/Reset/재시작 간 Stale 작업 경쟁 조건, `onDestroy()`의 `shutdownNow()`에 의한 쓰기 중단·파일 손상 위험 | **수정 완료** (`DiagnosticCapturePipeline` 도입: Bounded Queue=4, Generation Fence, `shutdownAndAwait`) |
| **P1** | P1-1 | `DeviceFrameCapture.kt` (`extractRawPlane`) | 빈 버퍼(`remaining=0`), 비정상 stride(`rowStride < lastRowValidSpan`), 잘린 버퍼(`remaining < minRequiredBytes`) 미검증으로 불완전 Plane이 `rgb_full_yuv_preserved=true`로 기록될 위험 | **수정 완료** (엄격한 Android YUV_420_888 경계 검증 및 `isValidForReconstruction` 조건 강제) |
| **P1** | P1-2 | `DeviceCaptureExporter.kt` (`verifyExportedZip`) | ZIP 내부 엔트리 이름 3개만 확인하고 `checksums.sha256` 기반 내부 파일 스트림 SHA-256 및 중복 엔트리를 검증하지 않음 | **수정 완료** (외부 ZIP SHA-256 + 내부 전체 파일 스트림 SHA-256 + 중복/누락 전수 검증) |
| **P1** | P1-3 | `DeviceOpenCvSelfTest.kt`, `DeviceValidationDebugActivity.kt` | 일부 `Mat` 생성이 `try` 외부에 있어 예외 시 누수 가능; 12번 단계 `"Exception & Crash Check"` 문구 과장; `onPause()` 중 활성 캡처 미정지 및 `onDestroy()` 후 UI 콜백 가드 누락 | **수정 완료** (전체 `Mat` `try/finally` 래핑, `"In-Process Runtime Exception Check"` 정직 표기, `onPause` 자동 정지, `isDestroyed` 가드) |
| **P2** | P2-1 | `DeviceValidationDebugActivity.kt`, `DeviceCaptureStorage.kt` | 프레임 드롭(`droppedQueueFull`, `droppedStaleOrStopped`) 및 최대 프레임 상한(`maxCapturedFrames`) 미기록·미제어 | **수정 완료** (`maxCapturedFrames = 300`, 드롭 통계 `manifest.json`/`timestamp_summary.json`/UI 기록) |
| **P3** | P3-1 | `DeviceValidationDebugActivity.kt` | 단일 Activity 내 UI/상태 문자열 빌더 길이 | **미수정 (정책상 P3 리팩터링 금지 준수)** |

---

## 14. 수정 내용과 변경 파일

`[FACT]` 최소 변경 원칙에 따라 `devicevalidation/` 및 `src/debug/`와 버전 파일만 수정함:

- **신규 파일 (2개):**
  - `android/app/src/main/java/com/onnode/depthpoc/devicevalidation/DiagnosticCapturePipeline.kt`
  - `android/app/src/test/java/com/onnode/depthpoc/devicevalidation/CapturePipelineSafetyAuditTest.kt`
- **최소 수정 파일 (7개):**
  - `android/app/build.gradle.kts` (`versionCode = 12`, `versionName = "0.9.7-phase8d1.1"`)
  - `android/app/src/main/java/com/onnode/depthpoc/devicevalidation/DeviceValidationModels.kt`
  - `android/app/src/main/java/com/onnode/depthpoc/devicevalidation/DeviceFrameCapture.kt`
  - `android/app/src/main/java/com/onnode/depthpoc/devicevalidation/DeviceCaptureStorage.kt`
  - `android/app/src/main/java/com/onnode/depthpoc/devicevalidation/DeviceCaptureExporter.kt`
  - `android/app/src/main/java/com/onnode/depthpoc/devicevalidation/DeviceOpenCvSelfTest.kt`
  - `android/app/src/debug/java/com/onnode/depthpoc/devicevalidation/DeviceValidationDebugActivity.kt`
  - `android/app/src/test/java/com/onnode/depthpoc/devicevalidation/StandaloneGalaxyValidationTest.kt` (헬퍼 `makeFullYuvRgb` 기본 `uRowStride`/`vRowStride`를 물리 규격에 맞게 보정 — 테스트 검증 조건·기대값 무변경)

---

## 15. 테스트 결과

- `[TEST PASS]` **신규 감사 테스트 `CapturePipelineSafetyAuditTest` — 20 / 20 PASS (0 failures, 0 errors, 0 skipped, 2.137s)**

| # | 검증 항목 | 테스트 메서드 | 결과 |
|---:|---|---|---|
| 1 | GL Thread / Storage Worker 분리 | `t01_glThreadAndStorageWorker_strictlySeparated` | `[TEST PASS]` |
| 2 | `Image.close()` 전 깊은 복사 & position 불변 | `t02_imageBufferDeepCopiedBeforeClose_andCallerPositionUnchanged` | `[TEST PASS]` |
| 3 | `Image.close()` 후 Buffer 무효화 안전 저장 | `t03_afterImageClose_storageWorkerNeverReferencesOriginalByteBuffer` | `[TEST PASS]` |
| 4 | Bounded Queue 최대 크기 유지 | `t04_boundedQueue_enforcesMaxCapacity` | `[TEST PASS]` |
| 5 | Queue Full 프레임 드롭 명시적 기록 | `t05_queueFull_recordsExplicitFrameDropsInManifestAndTimestampSummary` | `[TEST PASS]` |
| 6 | Capture Stop 후 저장 차단 | `t06_captureStop_blocksAllSubsequentFramePersistence` | `[TEST PASS]` |
| 7 | Generation Token 기반 Stale Worker 차단 | `t07_staleWorker_fencedOffByGenerationToken` | `[TEST PASS]` |
| 8 | Session 변경 시 작업 무효화 | `t08_sessionChange_invalidatesCrossSessionFrames` | `[TEST PASS]` |
| 9 | Y/U/V 원본 바이트 복원 (비0 position, 부분 행) | `t09_yuvPlanes_nonZeroPositionSmallerLimitAndLastRowPartialBounds_exactRestore` | `[TEST PASS]` |
| 10 | 비정상 Stride / 빈 버퍼 / 잘린 버퍼 / 누락 거부 | `t10_abnormalStrideEmptyBufferAndTruncatedBuffer_rejectedCleanly` | `[TEST PASS]` |
| 11 | Depth16 LE 무손실 + position + 13-bit/3-bit 분리 | `t11_depth16_nonZeroBufferPositionLittleEndianAndConfidenceBitSeparation` | `[TEST PASS]` |
| 12 | 저장 실패 시 부분 파일 롤백 & 중복 없음 | `t12_storageWriteFailure_rollsBackPartialFilesWithoutRetryDuplication` | `[TEST PASS]` |
| 13 | 외부 ZIP vs 내부 파일 SHA-256 불일치 검출 | `t13_sha256Mismatch_detectedForOuterZipAndInnerFiles` | `[TEST PASS]` |
| 14 | ZIP 내부 전수 무결성 & 누락/중복 검출 | `t14_zipInnerIntegrity_verifiesAllChecksumsAndDetectsMissingOrDuplicateEntries` | `[TEST PASS]` |
| 15 | Activity Destroy Graceful Worker Shutdown | `t15_activityDestroy_gracefulShutdownAwaitsInFlightAndBlocksNewWork` | `[TEST PASS]` |
| 16 | OpenCV Self-Test 정직 표기 & 예외 시 해제 | `t16_openCvSelfTest_honestExceptionWordingAndResourceCleanupOnException` | `[TEST PASS]` |
| 17 | 최대 캡처 프레임 수 상한 강제 | `t17_maxCapturedFramesCap_enforcedCleanly` | `[TEST PASS]` |
| 18 | 기존 `DEVICE_UNVERIFIED` 차단 유지 | `t18_deviceUnverified_blockingPolicyMaintained` | `[TEST PASS]` |
| 19 | 기존 `READY` 정책 회귀 | `t19_existingReadyPolicy_regression` | `[TEST PASS]` |
| 20 | 저장 용량 상한 초과 시 중단 & 부분 파일 0 | `t20_storageLimitExceeded_marksSessionFailedWithNoPartialFiles` | `[TEST PASS]` |

---

## 16. 기존 179개 회귀 테스트 결과

- `[TEST PASS]` **전체 실행 결과 (`.\gradlew.bat :app:testDebugUnitTest --no-daemon`, JDK 17): 199 / 199 PASS (기존 179 + 신규 20, failures=0, errors=0, skipped=0)**

| 테스트 스위트 | 테스트 수 | 실패 | 오류 | 스킵 | 소요 시간 | 상태 |
|---|---:|---:|---:|---:|---:|---|
| `com.onnode.depthpoc.corner.RgbBoxCornerDetectionTest` | 12 | 0 | 0 | 0 | 0.876s | `[TEST PASS]` |
| `com.onnode.depthpoc.devicevalidation.CapturePipelineSafetyAuditTest` | 20 | 0 | 0 | 0 | 2.137s | `[TEST PASS]` |
| `com.onnode.depthpoc.devicevalidation.DeviceValidationHarnessTest` | 24 | 0 | 0 | 0 | 0.647s | `[TEST PASS]` |
| `com.onnode.depthpoc.devicevalidation.StandaloneGalaxyValidationTest` | 26 | 0 | 0 | 0 | 0.813s | `[TEST PASS]` |
| `com.onnode.depthpoc.fusion.RgbdGeometryFusionTest` | 14 | 0 | 0 | 0 | 1.034s | `[TEST PASS]` |
| `com.onnode.depthpoc.fusion.RgbdHardeningAuditTest` | 18 | 0 | 0 | 0 | 0.756s | `[TEST PASS]` |
| `com.onnode.depthpoc.measure.FrameProvenanceIntegrityTest` | 10 | 0 | 0 | 0 | 0.285s | `[TEST PASS]` |
| `com.onnode.depthpoc.measure.MeasurementMathTest` | 9 | 0 | 0 | 0 | 0.074s | `[TEST PASS]` |
| `com.onnode.depthpoc.measure.MeasurementReliabilityTest` | 32 | 0 | 0 | 0 | 4.589s | `[TEST PASS]` |
| `com.onnode.depthpoc.multiframe.MultiFrameRgbdFusionTest` | 22 | 0 | 0 | 0 | 1.263s | `[TEST PASS]` |
| `com.onnode.depthpoc.ui.UserMeasurementUiTest` | 12 | 0 | 0 | 0 | 0.217s | `[TEST PASS]` |
| **합계** | **199** | **0** | **0** | **0** | **12.691s** | **`[TEST PASS]`** |

---

## 17. APK 빌드 결과 (P0/P1 코드 수정으로 신규 빌드)

- `[FACT]` `[TEST PASS]` **버전:** `versionCode = 12`, `versionName = "0.9.7-phase8d1.1"`, `applicationId = "com.onnode.depthpoc"`
- `[FACT]` **기존 APK 17종 전부 무손실 보존.**
- `[FACT]` **신규 PHASE 8-D.1.1 산출물:**

| 파일명 | ABI | 크기 (bytes) | SHA-256 | 빌드 상태 |
|---|---|---:|---|---|
| `apk-output/OnNodeDepthPoC-PHASE8D1_1-arm64-debug.apk` | `arm64-v8a` | `29,334,015` | `7C1E826AC31A0F047F070B41BE41849D63C1F8238966D0D06CE80C6D2EE94707` | `[TEST PASS]` |
| `apk-output/OnNodeDepthPoC-PHASE8D1_1-universal-debug.apk` | universal | `143,350,339` | `4F6B2006B15A6712454865CAF59B0A733956273561B985803C7BEED9CAD9AE6B` | `[TEST PASS]` |
| `android/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk` | androidTest | `366,594` | `6F3B9AC3C7EC3A678AD574E6431B9AD53C3C8708D7C32C612BF346D76EC95DAB` | `[TEST PASS]` |

---

## 18. 실기기 검증 여부

- `[NOT TESTED]` `[BLOCKED]`
  - `adb.exe devices -l` 결과 연결된 Galaxy 실기기 0대.
  - 따라서 실기기 설치, 아이콘 실행, ARCore 실시간 프레임 획득, OpenCV 실기기 실행, Y/U/V + Depth16 실기기 캡처, 카카오톡/Google Drive Sharesheet 수신 모두 **미실행 (`NOT TESTED`)**이며 `DEVICE_VERIFIED`를 부여하지 않음.

---

## 19. Galaxy 테스트 진행 가능 여부

- `[CODE AUDITED]` `[TEST PASS]` **Galaxy 실기기 수집 테스트 착수 가능 (READY FOR FIELD CAPTURE):**
  - 소스 코드 감사에서 발견된 P0(Depth16 `position()` 오프셋 버그, 무제한 큐/Stale Worker/종료 시 파일 손상 위험) 및 P1(YUV 비정상 stride 검증 누락, ZIP 내부 파일 SHA-256 미검증, Mat 예외 해제/문구 과장/`onPause` 캡처 미정지)이 모두 최소 변경으로 수정되었고 199/199 단위·회귀 테스트를 통과함.
  - **권장 설치 APK:** `apk-output/OnNodeDepthPoC-PHASE8D1_1-arm64-debug.apk` (Galaxy ARM64 기기용, 29.3 MB).
- `[BLOCKED]` **알고리즘 정확도 보정 / 엔진 통합 / READY 승격:** 여전히 실기기 수집 데이터 확보 전까지 진입 불가.

---

## 20. 남아 있는 위험과 다음 단계

- **남아 있는 실기기 미검증 위험 (`[NOT TESTED]`, `[UNCALIBRATED]`):**
  1. Galaxy 특정 모델에서 ARCore `acquireCameraImage()`가 고해상도(1080p 이상)를 기본 반환할 경우 `200 MB` 상한에 약 46프레임(~9초) 만에 도달할 수 있음 → 실기기 수집 시 `Storage` 및 `Frames` 로그 확인 필요.
  2. 실제 Galaxy `Image.Plane`의 `rowStride` / `pixelStride` / `position` 조합 및 ARCore Depth16 해상도·confidence 분포는 실기기 캡처 `frames.jsonl`에서 최초 확인 필요.
  3. 백그라운드/포그라운드 전환, 전화 수신 인터럽트, OS 프로세스 킬 및 Sharesheet 외부 앱(카카오톡/Google Drive) 실제 전송은 실기기 실행 검증 필요.
  4. RGB-Depth 물리 정합, Pose 90°/180° Drift, 실물 박스 Ground Truth 오차는 여전히 `[UNCALIBRATED]`.
- **다음 단계:**
  1. Galaxy 실기기에 `apk-output/OnNodeDepthPoC-PHASE8D1_1-arm64-debug.apk` 전달 및 설치
  2. **`OnNode Device Validation`** 아이콘 실행 → **`OpenCV Test`** → Test A~G 프로토콜 캡처 → **`Ground Truth`** 입력 → **`Export ZIP`** → **`Share ZIP`**으로 PC 전송
  3. 수집된 실제 Galaxy ZIP 데이터를 오프라인으로 해독·분석한 뒤 다음 PHASE 방향 결정
