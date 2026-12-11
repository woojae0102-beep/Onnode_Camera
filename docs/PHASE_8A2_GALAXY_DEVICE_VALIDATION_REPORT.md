# PHASE 8-A.2 — Galaxy Real Device Validation & OpenCV Runtime Verification Report

**작성일:** 2026-12-10  
**검증 대상 버전:** `versionCode = 6`, `versionName = 0.9.1-phase8a1`, `applicationId = com.onnode.depthpoc`  
**Git Branch / HEAD:** `main` / `888c1446e74f2c4602f5616457fd76445dad7c55` (앱 소스 코드 미수정, 기존 PHASE 7-A~8-A.1 미커밋 작업 보존) `[FACT]`

---

## 0. 작업 전 사전 확인 요약 `[FACT]`

- **ADB 경로:** `C:\Users\YHE\AppData\Local\Android\Sdk\platform-tools\adb.exe`
- **`adb devices -l` 실행 결과:**
  ```text
  List of devices attached
  (연결된 기기 없음)
  ```
- **지침 준수:** 연결된 Android 기기가 없으므로 이후 기기 설치·실행·Instrumentation Test·Logcat 수집을 **중단(미실행)** 하였으며, 앱 소스 코드를 수정하지 않음.

---

## 1. 기기 모델 및 Android 환경

| 항목 | 결과 | 태그 |
|---|---|---|
| 연결 기기 | 없음 (`adb devices -l` 빈 목록) | `[FACT]` |
| 제조사 / 모델명 | 미확인 (기기 미연결) | `[DEVICE TEST REQUIRED]` |
| Android 버전 / SDK 버전 | 미확인 (기기 미연결) | `[DEVICE TEST REQUIRED]` |
| ARCore 지원 여부 | 미확인 (기기 미연결) | `[DEVICE TEST REQUIRED]` |

---

## 2. ABI 및 OpenGL ES

| 항목 | 결과 | 태그 |
|---|---|---|
| CPU ABI / 지원 ABI 목록 (`ro.product.cpu.abilist`) | 미확인 — 기기 ABI 임의 가정 금지 | `[DEVICE TEST REQUIRED]` |
| OpenGL ES 정보 | 미확인 | `[DEVICE TEST REQUIRED]` |
| ARM64 지원 여부 | 미확인 (기기 연결 후 `ro.product.cpu.abilist`로 확인 후 설치 APK 결정 필요) | `[DEVICE TEST REQUIRED]` |

---

## 3. 설치 APK 및 SHA-256 `[FACT]`

설치 예정 APK 무결성은 로컬에서 검증 완료(설치 자체는 기기 미연결로 미실행):

| 파일 | 크기 | applicationId | versionCode / Name | SHA-256 | 설치 상태 |
|---|---:|---|---|---|---|
| `apk-output/OnNodeDepthPoC-PHASE8A1-arm64-debug.apk` | `29,070,923` bytes | `com.onnode.depthpoc` | `6` / `0.9.1-phase8a1` | `4E2FAE6C954005150D3899D316F1A3EF51A19BED5BDC9901F7BC8EDABBCA8B8A` | `[DEVICE TEST REQUIRED]` |
| `apk-output/OnNodeDepthPoC-PHASE8A1-universal-debug.apk` | `143,087,247` bytes | `com.onnode.depthpoc` | `6` / `0.9.1-phase8a1` | `F1DA3A823A7090813073CB4ADAD65A267B3CA9BF7312AC41E19AD83205EEFD3A` | `[DEVICE TEST REQUIRED]` (ARM64 미지원 시 대체) |

---

## 4. OpenCV Native Runtime 결과

| 확인 항목 | 합격 기준 | 결과 | 태그 |
|---|---|---|---|
| `OpenCV version` | `4.10.0` | 미실행 | `[DEVICE TEST REQUIRED]` |
| `initialized` | `true` | 미실행 | `[DEVICE TEST REQUIRED]` |
| `nativeLibraryLoaded` | `true` | 미실행 | `[DEVICE TEST REQUIRED]` |
| `activeBackend` | `OPENCV` | 미실행 | `[DEVICE TEST REQUIRED]` |
| `initialization duration` / `error` | 기록 | 미실행 | `[DEVICE TEST REQUIRED]` |

---

## 5. Instrumentation Test 결과

- 대상 명령: `./gradlew :app:connectedDebugAndroidTest`
- 대상 테스트: `OpenCvNativeRuntimeTest` (Native Library 로딩, version, Mat 생성, GaussianBlur, Canny, findContours, approxPolyDP, Mat release, 20회 반복 실행, `BoxCornerDetector`의 `OPENCV` 백엔드 4꼭짓점 검출)
- 결과: 기기 미연결로 **미실행** (성공으로 표시하지 않음) `[DEVICE TEST REQUIRED]`

---

## 6. RGB Camera 결과

- 카메라 영상 정상 / 검은 화면 / 권한 오류 / RGB Image 획득 실패 / OpenCV 처리 오류 확인: **미실행** `[DEVICE TEST REQUIRED]`

---

## 7. 박스 꼭짓점 검출 결과

| 테스트 대상 | 검출 성공 | 4꼭짓점 일치 | 오검출 | Backend / 시간 / drop / stale | 태그 |
|---|---|---|---|---|---|
| 1. 단순한 갈색 택배 박스 | — | — | — | — | `[DEVICE TEST REQUIRED]` |
| 2. 송장이 붙어 있는 박스 | — | — | — | — | `[DEVICE TEST REQUIRED]` |
| 3. 테이프가 여러 개 붙어 있는 박스 | — | — | — | — | `[DEVICE TEST REQUIRED]` |
| 4. 서로 다른 조명 환경의 박스 | — | — | — | — | `[DEVICE TEST REQUIRED]` |

---

## 8. Overlay 정렬 결과

- 4점 모서리 일치 / 회전 정합 / 크롭 오차 / 흔들림 / 화면 이탈 시 잔류 제거: **미실행** `[DEVICE TEST REQUIRED]`

---

## 9. 기존 Depth 기능 회귀 결과

- ARCore Session / Depth 획득 / Tracking / Heatmap / MeasurementEngine / READY / W·L·H·CBM / Save / Reset / Tracking LOST 실기기 회귀: **미실행** `[DEVICE TEST REQUIRED]`  
  *(참고: 기존 75/75 JVM 단위 테스트는 PHASE 8-A.1에서 통과 `[FACT]`)*

---

## 10. Reset 및 Tracking LOST 결과

- Reset 실행 후 이전 Session 결과/Overlay 제거, Tracking LOST 유도 및 복구, 백그라운드 진입·복귀: **미실행** `[DEVICE TEST REQUIRED]`

---

## 11. 성능 및 안정성 결과

- 3분 이상 연속 측정, 카메라 정지·강제 종료·OpenCV 오류·`ResourceExhaustedException` 반복·Worker 누적 여부: **미실행** `[DEVICE TEST REQUIRED]`

---

## 12. Logcat 오류 분석

- 기기 미연결로 미수집 `[DEVICE TEST REQUIRED]`
- 기기 연결 후 수집 명령:
  ```powershell
  adb logcat -c
  # 앱 실행 및 테스트 수행 후:
  adb logcat -d -v threadtime -s MainActivity:I OnNodeDepthDiag:I BackgroundRenderer:I OpenCvRuntime:I
  ```

---

## 13. 실패 항목과 원인

- **실기기 검증 차단 원인 `[FACT]`:** `adb devices -l`에 연결된 Galaxy 기기가 없음 (USB 디버깅 미연결 또는 기기 미접속).
- 코드 오류나 APK 손상은 발견되지 않음 (`arm64-debug.apk` 및 `universal-debug.apk` SHA-256 일치 확인 `[FACT]`).

---

## 14. PHASE 8-B 진입 가능 여부

| 진입 조건 | 상태 |
|---|---|
| 1. OpenCV Native 초기화 성공 | `[DEVICE TEST REQUIRED]` |
| 2. Android Instrumentation Test 통과 | `[DEVICE TEST REQUIRED]` |
| 3. 실제 RGB 이미지에서 `OPENCV` Backend 실행 확인 | `[DEVICE TEST REQUIRED]` |
| 4. 실제 박스 외곽 네 꼭짓점 검출 확인 | `[DEVICE TEST REQUIRED]` |
| 5. Overlay가 실제 모서리와 정렬 | `[DEVICE TEST REQUIRED]` |
| 6. 기존 Depth 측정 기능 정상 작동 | `[DEVICE TEST REQUIRED]` |
| 7. Reset 및 Tracking LOST 후 이전 결과 제거 | `[DEVICE TEST REQUIRED]` |
| 8. 심각한 카메라 및 Worker 오류 없음 | `[DEVICE TEST REQUIRED]` |

### 판정: **PHASE 8-B 진입 불가 (보류 — Galaxy 실기기 검증 선행 필요)**

### Galaxy 연결 후 즉시 실행할 검증 순서

1. Galaxy에서 **개발자 옵션 → USB 디버깅** 활성화 후 PC에 USB 연결 및 권한 승인
2. 기기 및 ABI 확인:
   ```powershell
   adb devices -l
   adb shell getprop ro.product.manufacturer
   adb shell getprop ro.product.model
   adb shell getprop ro.build.version.release
   adb shell getprop ro.build.version.sdk
   adb shell getprop ro.product.cpu.abilist
   ```
3. `arm64-v8a` 지원 확인 시 APK 설치:
   ```powershell
   adb install -r apk-output\OnNodeDepthPoC-PHASE8A1-arm64-debug.apk
   ```
4. Instrumentation Test 실행:
   ```powershell
   cd android
   .\gradlew.bat :app:connectedDebugAndroidTest --no-daemon
   ```
5. 앱 실행 → Debug 패널 및 실제 박스 4종 확인 → Logcat 수집 후 결과 공유
