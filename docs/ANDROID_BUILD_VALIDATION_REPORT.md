# PHASE 2-A — Android Build Validation Report

경로: `C:\Users\YHE\Desktop\OnNode_Dual_Platform_Depth_PoC`  
검증 일시: 2026-11-25 (Windows host)  
범위: 기존 Android ARCore Depth PoC 분석 · 환경 확인 · 빌드/실기기 실행 가능성 검증  
비범위: 신규 3D 측정 알고리즘, OnNode 본체/iOS 수정, 디자인 변경

판정 기준: **PASS** / **PARTIAL** / **FAIL** / **NOT TESTED**  
빌드 또는 실기기를 실제로 수행하지 못한 항목은 **NOT TESTED**로 표기한다.

---

## 요약

| # | 항목 | 판정 |
|---|---|---|
| 1 | 개발 환경 확인 | **FAIL** |
| 2 | 프로젝트 구조 및 의존성 | **PASS** (소스/선언 기준) |
| 3 | Gradle Sync | **NOT TESTED** |
| 4 | Debug APK 빌드 | **NOT TESTED** |
| 5 | 실기기 연결 | **NOT TESTED** |
| 6 | ARCore 지원 여부 | **NOT TESTED** |
| 7 | Depth API 지원 여부 | **NOT TESTED** |
| 8 | Depth 이미지 획득 | **NOT TESTED** |
| 9 | 발생 오류와 해결 | **PARTIAL** (정적 이슈 식별, 미해결) |
| 10 | 다음 실기기 테스트 준비 작업 | 문서화 완료 (아래 §10) |

**결론:** 본 호스트에는 Android Studio / JDK / Android SDK / ADB가 없어 Gradle Sync·Debug APK·실기기 Depth 검증을 수행하지 못했다. Android 소스와 `measurement_contract` 정합은 정적 분석상 구현되어 있으나, **빌드 성공·Depth 획득 성공으로 보고하지 않는다.**

---

## 1. 개발 환경 확인 결과 — FAIL

재조사 일시: 2026-11-25. 이전 `ENV_SURVEY.md`와 동일하게 툴체인 부재를 재확인했다. 설치되었다고 가정하지 않았다.

| 구성 요소 | 확인 방법 | 결과 |
|---|---|---|
| OS | `System.Environment` | Windows NT 10.0.19045.0 |
| Android Studio | `Program Files\Android`, LocalAppData, `studio64.exe`, winget list | **미설치** |
| JDK / JBR | `java -version`, `JAVA_HOME`, 표준 JDK 경로, winget | **미검출** (`JAVA_HOME` 비어 있음) |
| Gradle (global) | PATH | **없음** |
| Android SDK | `ANDROID_HOME` / `ANDROID_SDK_ROOT` / `%LOCALAPPDATA%\Android\Sdk` | **없음** |
| platform-tools / ADB | PATH 및 SDK 하위 경로 | **없음** |
| 연결된 Android 기기 | `adb devices` 불가; PnP에서 Android/ADB/Samsung/Pixel 등 식별명 없음 | **식별 불가** |
| `android/local.properties` | 파일 존재 여부 | **없음** (example만 존재) |
| Gradle Wrapper 실행 파일 | `gradlew` / `gradlew.bat` / `gradle-wrapper.jar` | **없음** (`gradle-wrapper.properties`만 존재) |

PATH에 Android/Java/JDK/Gradle/Studio 관련 항목 없음.

---

## 2. 프로젝트 구조 및 의존성 — PASS (정적)

### 2.1 디렉터리 구조 (Android)

```
android/
  app/
    build.gradle.kts
    proguard-rules.pro
    src/main/
      AndroidManifest.xml
      java/com/onnode/depthpoc/
        ar/   ArCoreSessionManager, CapabilityDetector, CapabilityState,
              DepthAcquisition, DepthFrameStats
        data/ MeasurementContract, MeasurementResultWriter
        ui/   MainActivity, DepthOverlayView
      res/    layout, values (themes/colors/strings)
  build.gradle.kts
  settings.gradle.kts
  gradle.properties
  gradle/wrapper/gradle-wrapper.properties
  local.properties.example
  README.md
```

공통 규격: `shared/measurement_contract.json`  
iOS / OnNode 본체: 본 작업에서 **미수정**.

### 2.2 Gradle / Kotlin / SDK

| 항목 | 값 | 출처 |
|---|---|---|
| Android Gradle Plugin | 8.7.2 | `android/build.gradle.kts` |
| Kotlin | 2.0.21 | `android/build.gradle.kts` |
| Gradle (wrapper URL) | 8.9 | `gradle-wrapper.properties` |
| compileSdk / targetSdk | 35 | `app/build.gradle.kts` |
| minSdk | 24 | `app/build.gradle.kts` |
| JVM | 17 | `compileOptions` / `kotlinOptions` |
| ARCore | `com.google.ar:core:1.47.0` | `app/build.gradle.kts` |
| ViewBinding | enabled | `app/build.gradle.kts` |
| applicationId | `com.onnode.depthpoc` | `app/build.gradle.kts` |

### 2.3 기능 코드 정적 확인

| 기능 | 구현 위치 | 정적 판정 |
|---|---|---|
| Depth AUTOMATIC 지원 검사 | `CapabilityDetector.checkDepthSupport` → `session.isDepthModeSupported(Config.DepthMode.AUTOMATIC)` | 코드 존재 |
| AUTOMATIC 활성화 | `ArCoreSessionManager.tryEnsureSession` — 지원 시에만 `config.depthMode = AUTOMATIC` | 코드 존재 |
| `acquireDepthImage16Bits()` | `DepthAcquisition.acquire` | 코드 존재 |
| Image.close() | `finally { depthImage?.close() }` | 코드 존재 |
| Pose | `camera.pose` → `CameraPoseSnapshot` (tx/ty/tz, qx..qw, matrix) | 코드 존재 |
| Tracking State | `TrackingState.TRACKING` 아니면 depth 미청구; UI/JSON 반영 | 코드 존재 |
| Heatmap | `depthToColor` + `DepthOverlayView` ARGB 오버레이 | 코드 존재 |
| JSON 저장 | `MeasurementResultWriter.writeToAppFiles` → app external `test-results/` | 코드 존재 |
| contract 호환 | `MeasurementResult` 필드가 `shared/measurement_contract.json` required 및 enum과 대응; `lwh_computed=false`, `marker_attached=false`, `platform=ANDROID`, `depth_provider=ARCORE_DEPTH\|NONE` | 정적 일치 |

Manifest: `CAMERA`, `android.hardware.camera.ar`, `com.google.ar.core=required`.

> 정적 분석 PASS는 **소스 존재·선언 정합**을 의미한다. 컴파일/런타임 성공을 의미하지 않는다.

---

## 3. Gradle Sync 결과 — NOT TESTED

수행하지 않음.

차단 사유:
1. JDK 17 미설치
2. Android SDK / `local.properties` 미설정
3. Android Studio 미설치
4. `gradlew` / `gradle-wrapper.jar` 부재 → CLI wrapper 동기화 불가

---

## 4. Debug APK 빌드 결과 — NOT TESTED

`./gradlew assembleDebug` 및 Android Studio Build를 **실행하지 않았다.**  
APK 산출물 없음. 빌드 성공으로 보고하지 않는다.

---

## 5. 실기기 연결 결과 — NOT TESTED

- ADB 부재로 `adb devices` 불가
- PnP에서 Android 기기로 식별 가능한 장치명 없음 (일반 `USB Composite Device`만 존재; Android 여부 확정 불가)
- USB 디버깅 승인/연결 상태 확인 불가

실기기 실행 성공으로 보고하지 않는다.

---

## 6. ARCore 지원 여부 — NOT TESTED

런타임 `ArCoreApk.checkAvailability` / `requestInstall` 코드는 있으나, 앱을 기기에 설치·실행하지 않아 실측 불가.

---

## 7. Depth API 지원 여부 — NOT TESTED

`isDepthModeSupported(AUTOMATIC)` 및 AUTOMATIC 설정 코드는 있으나, 실기기 Session 생성·검사 미수행.

---

## 8. Depth 이미지 획득 결과 — NOT TESTED

`acquireDepthImage16Bits()` 경로·heatmap·JSON 저장 코드는 있으나, 실제 Depth 프레임 획득을 관측하지 않았다.  
가짜/시뮬레이션 데이터로 성공 판정하지 않는다.

관련 런타임 항목 (Pose, Tracking State, JSON 생성)도 동일하게 **NOT TESTED**.

---

## 9. 발생한 오류와 해결 여부 — PARTIAL

빌드/런타임 오류는 툴체인·기기 부재로 **발생하지 않음(미실행)**.  
코드 정적 검토에서 다음을 식별했다. **임의 기능 삭제는 하지 않았고, 본 단계에서 소스 수정도 하지 않았다** (빌드 검증 불가 상태에서 수정 효과를 확인할 수 없음).

| 이슈 | 심각도 | 상태 |
|---|---|---|
| Android Studio / JDK 17 / SDK / ADB 미설치 | 차단 | 미해결 — 호스트 설치 필요 |
| `gradlew`, `gradlew.bat`, `gradle-wrapper.jar` 부재 | 차단 (CLI) | 미해결 — Studio Open 시 생성 또는 wrapper 재생성 필요 |
| `local.properties` 부재 | 차단 | 미해결 — SDK 경로 설정 필요 (`local.properties.example` 참고) |
| `ArCoreSessionManager.kt`에서 `Frame` 타입 사용, import 누락 | 예상 컴파일 오류 | **해결(소스)** — 2026-11-25 `import com.google.ar.core.Frame` 추가. 실 컴파일은 툴체인 부재로 **NOT TESTED** |
| `DepthAcquisition.kt` 내 미사용 `ShortBuffer.allocate` 지역 변수 | 경미 | 미조치 (경고 가능, 기능 영향 낮음) |

OnNode 저장소 / iOS / 디자인 / ARCore Depth 구현 대체: **변경 없음**.

---

## 10. 다음 실기기 테스트에 필요한 작업

도구체인 준비 후 아래 순서로 PHASE 2-A를 재개한다.

1. **Android Studio** (Ladybug+ 권장) 설치 — 동봉 JBR(JDK 17) 사용 가능
2. **Android SDK 35** + **platform-tools**(ADB) + build-tools 설치
3. `android/local.properties`에 `sdk.dir=...` 설정 (`local.properties.example` 참고)
4. Android Studio에서 `android/` Open → Gradle Sync (wrapper jar/스크립트 자동 생성 유도)
5. 정적 이슈: `ArCoreSessionManager`에 `import com.google.ar.core.Frame` 추가 후 Sync/컴파일 확인
6. **Debug APK** `assembleDebug` 성공 확인
7. ARCore Depth 지원 실기기 USB 연결 + 개발자 옵션/USB 디버깅 + `adb devices`로 인식 확인
8. Google Play Services for AR 설치 상태 확인
9. 앱 설치·실행 후 UI에서 확인:
   - capability: ARCore / `depthSupported`
   - Depth Mode AUTOMATIC 활성
   - `depth: OK WxH` (실제 `acquireDepthImage16Bits` 성공)
   - tracking: `TRACKING`
   - heatmap 갱신
10. «결과 저장» → 기기 `Android/data/com.onnode.depthpoc/files/test-results/*.json` 생성 확인 후 호스트 `test-results/android/`로 복사
11. Depth 미획득 시 성공으로 보고하지 말 것 (`DEPTH_UNSUPPORTED` / `DEPTH_DATA_UNAVAILABLE` / Tracking 실패 구분)

---

## 수행 / 미수행 구분

| 수행함 | 수행하지 않음 |
|---|---|
| Android 소스·Gradle·Manifest·contract 정적 분석 | Gradle Sync |
| 호스트 개발 환경 재조사 (Studio/JDK/SDK/ADB/USB) | Debug APK 빌드 |
| 빌드 차단 요인 및 정적 컴파일 리스크 문서화 | APK 설치·실기기 실행 |
| 본 보고서 작성 | ARCore/Depth/Pose/Tracking/JSON 런타임 실측 |
| | Android/iOS/OnNode 소스 기능 변경 |

---

## 관련 문서

- [ENV_SURVEY.md](ENV_SURVEY.md) — 호스트 환경 조사
- [PHASE2_REPORT.md](PHASE2_REPORT.md) — PHASE 2 종합
- [DEVICE_COMPATIBILITY.md](DEVICE_COMPATIBILITY.md)
- [TEST_PROTOCOL.md](TEST_PROTOCOL.md)
- `android/README.md`
