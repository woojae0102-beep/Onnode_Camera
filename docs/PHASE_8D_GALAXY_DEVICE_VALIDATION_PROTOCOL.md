# PHASE 8-D — Galaxy Device Validation Protocol

- **적용 대상 APK:** `apk-output/OnNodeDepthPoC-PHASE8D-arm64-debug.apk` (`com.onnode.depthpoc`, `versionCode=10`, `0.9.5-phase8d`)
- **Instrumentation APK:** `android/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk`
- **Debug 진단 진입점 실행 명령:**
  ```bash
  adb install -r apk-output/OnNodeDepthPoC-PHASE8D-arm64-debug.apk
  adb shell am start -n com.onnode.depthpoc/com.onnode.depthpoc.devicevalidation.DeviceValidationDebugActivity
  ```
- **규칙:** 실제 Galaxy 기기에서 측정하지 않은 항목은 반드시 `NOT_TESTED`로 기록한다. 모든 수집 데이터는 `DEVICE_CAPTURED_UNVERIFIED`로 분류되며, 본 프로토콜 통과 전까지 `DEVICE_VERIFIED`를 부여하지 않는다.

---

## Test A — Native Runtime (OpenCV ARM64)
- **실행 명령:**
  ```bash
  adb install -r android/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
  adb shell am instrument -w -e class com.onnode.depthpoc.devicevalidation.DeviceOpenCvValidationTest com.onnode.depthpoc.test/androidx.test.runner.AndroidJUnitRunner
  adb shell am instrument -w -e class com.onnode.depthpoc.corner.OpenCvNativeRuntimeTest com.onnode.depthpoc.test/androidx.test.runner.AndroidJUnitRunner
  ```
- **기록 항목:** 실제 기기 모델, Android Version, ABI(`arm64-v8a`), OpenCV Version(`4.10.0`), Native Load 성공 여부, Mat 생성/해제, GaussianBlur/Canny/findContours/approxPolyDP, 20회 반복 시간(ms), 4-Corner Detection 정확성, 예외/Crash 여부.
- **현재 상태:** `NOT_TESTED` (Galaxy 미연결)

## Test B — RGB-Depth Alignment
- **절차:**
  1. 평면 벽 또는 고대비 물리 기준점(코너/체커보드/테이프 마커)을 카메라 정면 1.0m에 배치.
  2. `DeviceValidationDebugActivity`에서 **Capture Start** → 10~20 프레임 수집 → **Capture Stop** → **Export ZIP**.
  3. ZIP 내 `diagnostics/alignment_*.json`, `rgb/*.yuv_y.bin`, `depth16/*.depth16.bin` 추출.
- **기록 항목:**
  - 동일 물리적 기준점의 RGB 좌표 `(u_rgb, v_rgb)` vs Depth16 경계 실제 좌표 `(u_depth_true, v_depth_true)`
  - ARCore `transformCoordinates2d` 결과 vs Pinhole Intrinsics 결과
  - X/Y축 방향 일치 여부 (`xAxisDirectionSame`, `yAxisDirectionSame`)
  - Crop Offset (`cropOffsetPx`)
  - `mappingDifferencePixels` (평균/최대 px) 및 `invalidMappingCount / total` 비율
- **주의:** 두 변환 방식의 차이가 작다는 것만으로 정합 검증 완료로 간주하지 않으며, 반드시 물리 기준점 실측 오차로 판정한다.
- **현재 상태:** `NOT_TESTED`

## Test C — Timestamp & Frame Integrity
- **절차:** Test B에서 내보낸 ZIP의 `frames.jsonl` 및 `diagnostics/timestamp_summary.json` 분석.
- **기록 항목:**
  - `frame_timestamp_ns`, `rgb_timestamp_ns`, `depth_timestamp_ns`
  - `rgb_depth_skew_ns` (평균 / P95 / 최대 ms)
  - `frame_rgb_skew_ns`, `frame_depth_skew_ns`
  - `frame_sequence` 누락 여부, `NotYetAvailableException` / `ResourceExhaustedException` 발생 빈도
- **현재 상태:** `NOT_TESTED`

## Test D — Pose Stability (Multi-View)
- **절차:** 고정된 중형 박스를 바닥/테이블에 놓고 `DeviceValidationDebugActivity`로 캡처하면서 다음 경로로 카메라 이동:
  1. 정면 → 측면 (90° 회전)
  2. 정면 → 상단 (고도 상승)
  3. 180° 반주 이동 후 최초 정면 위치 복귀
- **기록 항목 (`diagnostics/pose_summary.json`):**
  - Translation X/Y/Z, Rotation Quaternion, 프레임 간 Translation/Rotation Delta
  - 복귀 시 동일 물리 코너의 World 좌표 변화량(m) 및 Point Cloud Ghosting(이중 벽) 여부
  - `TRACKING` → `PAUSED` 전환 횟수
- **현재 상태:** `NOT_TESTED`

## Test E — Multi-Frame Capture (Same-Box vs Different-Box)
- **절차:**
  1. 세션 1: 동일 박스의 정면 → 측면 → 상단을 연속 촬영하여 ZIP 내보내기.
  2. 세션 2: 박스 A를 촬영하다가 옆의 다른 박스 B로 카메라를 급이동하여 별도 촬영.
- **기록 항목:**
  - 오프라인 진단 리플레이 시 세션 1의 3면(`FRONT`/`SIDE`/`TOP`) 정상 누적 여부
  - 세션 2에서 박스 B 진입 시 `BoxInstanceTracker`가 `ASSOCIATION_FAILED`로 혼합 차단하는지 여부
- **현재 상태:** `NOT_TESTED`

## Test F — Real Dimension Ground Truth (소형 / 중형 / 대형 박스)
- **축 기준 (기존 `BoxDimensionCalculator` 및 8-C 동일):**
  - `heightMm`: 중력 / World `+Y` 방향 수직 높이 (mm)
  - `widthMm <= lengthMm`: 수평 바닥 두 변 중 짧은 변(`W`)과 긴 변(`L`) (mm)
- **절차:**
  1. 소형·중형·대형 박스 각 1종을 줄자로 3회 실측하여 `GroundTruthBoxRecord`에 수동 입력(자동 생성 금지).
  2. 각 박스당 최소 3회 이상 촬영(기존 `MainActivity` Depth-only 결과 + `DeviceValidationDebugActivity` Raw Capture).
  3. 실측 Ground Truth 대비 기존 Depth-only W/L/H/CBM 오차(mm, %) 및 오프라인 8-C 후보 오차 비교 기록.
- **현재 상태:** `NOT_TESTED`

## Test G — Performance & Reliability
- **절차:** 3분 연속 캡처 및 Export ZIP 수행 중 `adb shell dumpsys meminfo com.onnode.depthpoc`, `adb logcat`, 배터리 온도 확인.
- **기록 항목:**
  - 프레임당 캡처/저장 시간(ms), 실질 FPS
  - Queue Drop / Frame Drop 수
  - PSS 메모리(MB), 저장 용량(MB), 기기 발열(°C), ANR/Crash 여부
- **현재 상태:** `NOT_TESTED`
