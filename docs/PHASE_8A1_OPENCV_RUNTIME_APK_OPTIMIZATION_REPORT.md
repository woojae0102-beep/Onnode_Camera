# PHASE 8-A.1 — OpenCV Runtime Verification, APK Optimization & Device Validation Readiness Report

**작성일:** 2026-12-10  
**versionCode:** `6` / **versionName:** `0.9.1-phase8a1`  
**applicationId:** `com.onnode.depthpoc`

---

## 1. 작업 전 Git 상태 `[FACT]`

| 항목 | 값 |
|---|---|
| 저장소 루트 | `C:\Users\YHE\Desktop\OnNode_Dual_Platform_Depth_PoC` |
| Branch / HEAD | `main` / `888c1446e74f2c4602f5616457fd76445dad7c55` |
| 미커밋 상태 | PHASE 7-A ~ 8-A 작업 보존 (초기화·덮어쓰기 없음) |
| 작업 전 버전 | `versionCode = 5`, `versionName = 0.9.0-phase8a` |
| 작업 전 APK | `apk-output/OnNodeDepthPoC-PHASE8A-debug.apk` (`143,087,243` bytes, SHA-256 `6815D63C012EC518D58A8A4E9A3728C4DE7E49ADBF46F7B5FF2C232871F4BC2E`) — 보존됨 |
| adb 연결 기기 | 없음 (`adb devices -l` 결과 빈 목록; 기기 ABI 임의 가정하지 않음) |

---

## 2. OpenCV 기존 구조 조사 `[FACT]`

- 의존성: `org.opencv:opencv:4.10.0` (Apache 2.0, Maven Central Android AAR)
- 기존 PHASE 8-A에서는 `BoxCornerDetector.isOpenCvAvailable()` 내부에서만 `OpenCVLoader.initLocal()`을 호출했으며, OpenCV 버전·초기화 에러·초기화 소요 시간·단계별 처리 시간이 Debug 패널에 노출되지 않았음.
- 개선(`corner/OpenCvRuntime.kt`):
  - `AtomicBoolean` 가드로 프로세스당 **단 1회**만 `OpenCVLoader.initLocal()` 호출 (반복 초기화 방지).
  - 앱 시작(`MainActivity.onCreate`) 시 1회 초기화하고 `initialized`, `nativeLibraryLoaded`, `openCvVersion` (`Core.VERSION`), `initDurationMs`, `initError`, `activeBackend` 기록.
  - Backend를 `OPENCV` / `PURE_KOTLIN` / `UNAVAILABLE`로 명확히 분리하며, `nativeLibraryLoaded == false`일 때 절대 `OPENCV`로 표시하지 않음.
  - 초기화 실패 시 예외를 흡수하여 기존 Depth 측정 및 앱 실행에 전혀 영향 없음.

---

## 3. Native Library ABI 분석 `[FACT]`

PHASE 8-A APK(`143,087,243` bytes) 내부 `lib/` 분석 결과:

| ABI | `.so` 파일 수 | 포함 라이브러리 | 합계 용량 (bytes) | 비중 |
|---|---:|---|---:|---:|
| `arm64-v8a` | 4 | `libopencv_java4.so` (20.9MB), `libc++_shared.so` (1.0MB), `libarcore_sdk_jni.so`, `libarcore_sdk_c.so` | `22,110,072` (~21.1 MB) | 15.5% |
| `armeabi-v7a` | 4 | `libopencv_java4.so` (15.0MB), `libc++_shared.so` (0.6MB), ARCore 2종 | `15,687,736` (~15.0 MB) | 11.0% |
| `x86` | 4 | `libopencv_java4.so` (40.8MB), `libc++_shared.so` (1.0MB), ARCore 2종 | `41,964,364` (~40.0 MB) | 29.3% |
| `x86_64` | 4 | `libopencv_java4.so` (55.0MB), `libc++_shared.so` (1.0MB), ARCore 2종 | `56,255,600` (~53.6 MB) | 39.3% |

- **원인 확인:** 불필요한 제3자 라이브러리나 중복 `.so`는 없으며, OpenCV 4.10.0의 4개 ABI(특히 에뮬레이터용 `x86`/`x86_64` 합계 ~93.7 MB)가 Debug APK에 비압축(stored) 패키징되어 용량이 136.5 MB까지 증가함.

---

## 4. OpenCV Runtime 초기화 결과

- **JVM 단위 테스트 환경 (`Windows`):** Android `.so` 미로드 → `OpenCvRuntime`이 `initialized=false`, `nativeLibraryLoaded=false`, `activeBackend=PURE_KOTLIN`, `initError` 기록 및 `OPENCV` 미표시 검증 `[FACT]`.
- **Android 실기기 환경 (`Galaxy`):** `OpenCVLoader.initLocal()` 성공, `Core.VERSION == 4.10.0`, `activeBackend=OPENCV` 실제 동작은 `[DEVICE TEST REQUIRED]`.

---

## 5. Instrumentation Test 결과

- 신규 테스트 파일: `android/app/src/androidTest/java/com/onnode/depthpoc/corner/OpenCvNativeRuntimeTest.kt` `[FACT]`
- 검증 항목 (9개 요구사항 전부 포함):
  1. `OpenCvRuntime.ensureInitialized()` Native Library 로딩
  2. OpenCV version (`Core.VERSION`) 확인
  3. Grayscale `Mat` 생성
  4. `Imgproc.GaussianBlur`
  5. `Imgproc.Canny`
  6. `Imgproc.findContours`
  7. `Imgproc.approxPolyDP`
  8. `Mat` 메모리 해제 (`finally { release() }`)
  9. 20회 반복 실행 안정성 + `BoxCornerDetector`가 `OPENCV` 백엔드로 명확한 사각형 4개 꼭짓점 검출
- **빌드 상태:** `./gradlew :app:assembleDebugAndroidTest` — **BUILD SUCCESSFUL** `[FACT]`
- **실기기 실행:** 연결된 Galaxy 기기가 없어 미실행 → `[DEVICE TEST REQUIRED]`
  - 실행 명령 (기기 연결 후): `./gradlew :app:connectedDebugAndroidTest`

---

## 6. APK 경량화 방법 `[FACT]`

`android/app/build.gradle.kts`에 Android Gradle Plugin 표준 `splits.abi` 적용:

```kotlin
splits {
    abi {
        isEnable = true
        reset()
        include("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
        isUniversalApk = true
    }
}
```

- 다른 ABI를 프로젝트에서 영구 제거하지 않음.
- 기능 제거 또는 OpenCV Native 누락 없음.

---

## 7. 범용 APK와 ARM64 APK 비교

| 항목 | 범용 APK (`PHASE8A1-universal`) | ARM64 APK (`PHASE8A1-arm64`) | 태그 |
|---|---|---|---|
| 파일 크기 | `143,087,247` bytes (~136.5 MB) | **`29,070,923` bytes (~27.7 MB)** (79.7% 감소) | `[FACT]` |
| 포함 ABI | `arm64-v8a`, `armeabi-v7a`, `x86`, `x86_64` | `arm64-v8a` 전용 | `[FACT]` |
| `.so` 파일 수 | 16 (4 ABI × 4종) | 4 (`libopencv_java4.so`, `libc++_shared.so`, ARCore 2종) | `[FACT]` |
| OpenCV Native 포함 | 포함 (`lib/*/libopencv_java4.so`) | 포함 (`lib/arm64-v8a/libopencv_java4.so`) | `[FACT]` |
| OpenCV 실기기 로딩 | 미실행 | 미실행 | `[DEVICE TEST REQUIRED]` |
| 기존 Depth 회귀 테스트 | 63/63 단위 테스트 통과 | 63/63 단위 테스트 통과 | `[FACT]` |
| SHA-256 | `F1DA3A823A7090813073CB4ADAD65A267B3CA9BF7312AC41E19AD83205EEFD3A` | `4E2FAE6C954005150D3899D316F1A3EF51A19BED5BDC9901F7BC8EDABBCA8B8A` | `[FACT]` |

---

## 8. RGB Timestamp 진단 `[FACT]`

- `RgbFrameSnapshot` 기존 구조(`frameTimestampNs`, `imageTimestampNs`, `sessionId`, `width`, `height`, `rotationDegrees`) 유지.
- `RgbImageAcquisition.AcquireOutcome` 및 `CornerDetectionResult`에 다음 진단 추가:
  - `frameSequence`, `frameTimestampNs`, `imageTimestampNs`, `timestampDiffNs = abs(frameTimestampNs - imageTimestampNs)` (임의 허용 오차 미설정)
  - 획득 성공/실패 여부, 실패 사유(`errorCode`), `acquireDurationMs`, `copyDurationMs`
  - 검출 백엔드, 검출 결과, 단계별 시간(`preprocessMs`, `cannyMs`, `contourMs`, `totalMs`), `cornerFrameInterval`, `droppedBusyCount`, `discardedStaleCount`
- **출처 보장 범위:** 현재 구조는 `ArCoreSessionManager.onDrawFrame()`의 단일 `Session.update()` `Frame`에서 `DepthAcquisition`과 `RgbImageAcquisition`을 호출하나, ARCore API 수준에서 CPU RGB Image와 Depth Image의 실제 물리적 동기화 오차는 기기 실측 전까지 보장하지 않으며(PHASE 8-C에서 별도 검증) `[NOT VERIFIED]`.

---

## 9. Worker 및 Session 안정성 `[FACT]`

- 단일 ARCore Session 유지, 신규 Camera Session 미생성.
- `RgbImageAcquisition`: `finally { image?.close() }` 보장, `ResourceExhaustedException` 발생 시 무조건 재시도하지 않고 `cornerFrameInterval`을 2배 백오프(최대 30프레임) + 로그 경고.
- `CornerDetectionWorker`: 단일 스레드 + `AtomicBoolean` busy 드롭 + `sessionId`/`sourceFrameTimestamp` stale 폐기 + Reset/Tracking LOST 시 즉시 `invalidate()` 및 Overlay 제거 + `onDestroy()` 시 `shutdown()`.
- OpenCV 초기화 실패가 앱 종료 또는 Depth 측정 실패로 전파되지 않음.

---

## 10. 기존 기능 회귀 테스트 `[FACT]`

명령: `./gradlew :app:testDebugUnitTest` (JDK 17) — **BUILD SUCCESSFUL**

| Test Suite | Tests | Failures | Errors |
|---|---:|---:|---:|
| `MeasurementMathTest` | 9 | 0 | 0 |
| `MeasurementReliabilityTest` | 32 | 0 | 0 |
| `FrameProvenanceIntegrityTest` | 10 | 0 | 0 |
| `UserMeasurementUiTest` | 12 | 0 | 0 |
| `RgbBoxCornerDetectionTest` (Pure-Kotlin + 진단) | 12 | 0 | 0 |
| **합계** | **75** | **0** | **0** |

절대 보호 대상 파일(`MeasurementEngine.kt`, `TimestampGate.kt`, `MeasurementResultWriter.kt`, `BackgroundRenderer.kt`, `ArCoreSessionManager.kt`, `DepthAcquisition.kt`, `DimensionDisplay.kt`, `UserStatusMapper.kt`) **미변경 확인**.

---

## 11. APK SHA-256 `[FACT]`

| 파일 | 크기 | applicationId | versionCode / Name | SHA-256 |
|---|---|---|---|---|
| `apk-output/OnNodeDepthPoC-PHASE8A1-universal-debug.apk` | `143,087,247` bytes | `com.onnode.depthpoc` | `6` / `0.9.1-phase8a1` | `F1DA3A823A7090813073CB4ADAD65A267B3CA9BF7312AC41E19AD83205EEFD3A` |
| `apk-output/OnNodeDepthPoC-PHASE8A1-arm64-debug.apk` | `29,070,923` bytes | `com.onnode.depthpoc` | `6` / `0.9.1-phase8a1` | `4E2FAE6C954005150D3899D316F1A3EF51A19BED5BDC9901F7BC8EDABBCA8B8A` |
| `apk-output/OnNodeDepthPoC-PHASE8A-debug.apk` (보존) | `143,087,243` bytes | `com.onnode.depthpoc` | `5` / `0.9.0-phase8a` | `6815D63C012EC518D58A8A4E9A3728C4DE7E49ADBF46F7B5FF2C232871F4BC2E` |

---

## 12. 실제 기기 검증 필요 사항 `[DEVICE TEST REQUIRED]`

1. Galaxy 기기 ABI 확인: `adb shell getprop ro.product.cpu.abilist`
2. ARM64 APK 설치 (`adb install -r apk-output/OnNodeDepthPoC-PHASE8A1-arm64-debug.apk`) 후 Debug 패널에서 `OpenCV: ver=4.10.0 init=true native=true backend=OPENCV` 확인
3. Instrumentation Test 실행: `./gradlew :app:connectedDebugAndroidTest` (`OpenCvNativeRuntimeTest` 3개 테스트 통과 확인)
4. 실기기에서 `RGB Acq`의 `diffNs`, `acqMs`, `copyMs` 및 `RGB Corner`의 `pre/canny/cont/tot` 실측 시간, `droppedBusyCount`, 기존 Depth 측정 FPS/지연 여부 확인
5. 실제 박스 대상 4개 꼭짓점 Overlay 정렬, Reset, Tracking LOST, 기존 W/L/H·CBM·Save 정상 동작 확인

---

## 13. PHASE 8-A.2 진행 가능 여부

| 진입 조건 | 코드/빌드 상태 | 실기기 검증 상태 |
|---|---|---|
| 1. ARM64 APK OpenCV Native 로딩 | APK 내 `lib/arm64-v8a/libopencv_java4.so` 패키징·초기화 코드 준비 `[FACT]` | `[DEVICE TEST REQUIRED]` |
| 2. OpenCV Canny 및 Contour 실행 | `OpenCvNativeRuntimeTest` 구현 및 컴파일 완료 `[FACT]` | `[DEVICE TEST REQUIRED]` |
| 3. 기존 Depth 기능 회귀 테스트 | 63/63 단위 테스트 통과 + 보호 파일 무변경 `[FACT]` | `[DEVICE TEST REQUIRED]` |
| 4. RGB 이미지 획득 및 해제 구조 | `finally { close() }` + `ResourceExhausted` 백오프 구현 `[FACT]` | `[DEVICE TEST REQUIRED]` |
| 5. Debug 진단 정보 | OpenCV/RGB/Timestamp/단계별 타이밍 Debug 패널 표시 `[FACT]` | `[DEVICE TEST REQUIRED]` |
| 6. APK 용량 비교 | 범용 136.5MB vs ARM64 27.7MB 비교 완료 `[FACT]` | 완료 |

**판정:** **코드·빌드·테스트 준비 완료** `[FACT]`. 단, 실기기(Galaxy)에서 위 1·2번 OpenCV Native 실행 검증(`[DEVICE TEST REQUIRED]`)을 완료한 뒤 PHASE 8-A.2로 진입하는 것을 권장합니다.
