# PHASE 2-A — Android 실기기 테스트 준비 점검

경로: `C:\Users\YHE\Desktop\OnNode_Dual_Platform_Depth_PoC`  
점검 일시: 2026-11-25  
범위: Android ARCore Depth PoC 소스 점검 + 호스트 빌드 환경 확인  
비범위: OnNode 본체, FastAPI 연동, iOS, L/W/H 측정, 디자인 변경

판정: **OK** (구현 확인) / **GAP** (미흡·누락) / **BLOCKED** (호스트에서 불가) / **N/A**

---

## 프로젝트 목적 정렬

| 원칙 | 본 PoC 상태 |
|---|---|
| OnNode ERP는 Next.js PWA 유지 | 본 폴더는 본체와 분리된 PoC |
| 네이티브는 3D 치수 측정용 | PHASE 2는 Depth 획득만 (`lwh_computed=false`) |
| Android = Kotlin + ARCore Depth | 소스에 해당 스택 사용 |
| 결과는 추후 FastAPI로 전달 | **미구현** (로컬 JSON만) — 의도된 범위 밖 |
| Measurement 승인 구조 유지 | API 미연동 — Package 자동 반영 코드 **없음** |

---

## A. 기존 Android 프로젝트 점검

| # | 항목 | 판정 | 근거 |
|---|---|---|---|
| 1 | 프로젝트 구조 | **OK** | `android/app` 단일 모듈, `ar` / `data` / `ui` 패키지, res/Manifest 존재 |
| 2 | Gradle 설정·호환성 | **OK** (선언) | AGP 8.7.2 + Gradle 8.9 URL + JDK 17 — 선언상 정합. **실 Sync는 BLOCKED** |
| 3 | Kotlin 버전 | **OK** | `2.0.21` (`android/build.gradle.kts`) |
| 4 | Android Gradle Plugin | **OK** | `8.7.2` |
| 5 | compileSdk / minSdk / targetSdk | **OK** | 35 / 24 / 35 |
| 6 | ARCore 의존성 | **OK** | `com.google.ar:core:1.47.0` |
| 7 | AndroidManifest 권한 | **OK** | `CAMERA`, `camera.ar`, `glEsVersion 2`, `com.google.ar.core=required` |
| 8 | 카메라 권한 요청·거부 | **OK** (기본) | `MainActivity.ensureCameraPermission` + 거부 시 `PERMISSION_DENIED` 표시. rationale 문자열은 있으나 다이얼로그에 **미연결** (경미 GAP) |
| 9 | ARCore 설치·지원 확인 | **OK** | `ArCoreApk.checkAvailability` / `requestInstall` |
| 10 | Depth API 지원 확인 | **OK** | `session.isDepthModeSupported(AUTOMATIC)` |
| 11 | Depth AUTOMATIC 설정 | **OK** | 지원 시에만 `Config.DepthMode.AUTOMATIC`, 아니면 `DISABLED` |
| 12 | `acquireDepthImage16Bits` + 해제 | **OK** | `DepthAcquisition.acquire` + `finally { depthImage?.close() }` |
| 13 | Pose 수집 | **OK** | `camera.pose` → tx/ty/tz, qx..qw, matrix_4x4 |
| 14 | Depth 시각화 | **OK** | `depthToColor` + `DepthOverlayView` heatmap |
| 15 | JSON 저장 | **OK** | `MeasurementResultWriter` → app external `test-results/`, `measurement_contract` 필드 대응 |
| 16 | 예외·리소스 정리 | **OK** | Session `pause`/`close`, Image close, `UnavailableException`/`NotYetAvailableException` 처리 |

### A — 빌드 산출물·Wrapper

| 항목 | 판정 | 비고 |
|---|---|---|
| `gradlew` / `gradlew.bat` | **GAP** | 없음 |
| `gradle-wrapper.jar` | **GAP** | 없음 (`gradle-wrapper.properties`만 있음) |
| `local.properties` | **GAP** | example만 있음 |
| Debug APK | **BLOCKED** | 툴체인 부재로 미빌드 |

### A — 이번 준비에서 적용한 최소 수정

| 파일 | 변경 | 이유 |
|---|---|---|
| `ArCoreSessionManager.kt` | `import com.google.ar.core.Frame` 추가 | `onFrame` 콜백 타입에 `Frame` 사용 — 미import 시 컴파일 실패 예상 |

Depth 알고리즘 대체·기능 삭제·디자인 변경 없음.

---

## B. Android 빌드 가능 상태 (호스트 재확인 2026-11-25)

| 구성 요소 | 결과 |
|---|---|
| Android Studio | **미설치** |
| JDK / `java` | **미검출** (`JAVA_HOME` 비어 있음) |
| Android SDK | **없음** (`%LOCALAPPDATA%\Android\Sdk` 없음) |
| ADB | **없음** |
| winget (Android Studio / OpenJDK) | 설치 패키지 **없음** |

**빌드 가능 상태: 미확보 (BLOCKED).**  
소스 쪽 정적 준비는 가능하나, 본 PC에서 Sync/APK/실기기 실행은 툴체인 설치 전까지 불가하다. 설치되었다고 가정하지 않는다.

비개발자용: 프로젝트 루트 `build_apk.bat` + `SIMPLE_TEST_GUIDE.md`  
(`gradlew.bat` / `gradle-wrapper.jar` 추가됨. APK 산출 경로는 `apk-output\OnNodeDepthPoC-debug.apk`)

---

## 실기기 테스트 전 체크리스트 (호스트 작업)

1. [ ] Android Studio (Ladybug+) 설치 — 동봉 JBR(JDK 17) 사용
2. [ ] SDK Platform 35 + build-tools + platform-tools(ADB) 설치
3. [ ] `android/local.properties`에 `sdk.dir=...` 기록
4. [ ] Android Studio에서 `android/` Open → Gradle Sync (wrapper 생성 유도)
5. [ ] `assembleDebug` 성공 확인
6. [ ] ARCore Depth 지원 기기 USB 연결 + 개발자 옵션/USB 디버깅
7. [ ] `adb devices`에 device 표시
8. [ ] Play Services for AR 설치
9. [ ] 앱 실행 후 UI에서 depth OK / tracking TRACKING / heatmap 확인
10. [ ] «결과 저장» JSON 생성 → `test-results/android/`로 복사

Depth 미획득 시 성공으로 보고하지 말 것.

---

## 수행 / 미수행

| 수행함 | 수행하지 않음 |
|---|---|
| A1–A16 소스 기준 전수 점검 | Gradle Sync / Debug APK 빌드 |
| 호스트 Studio·JDK·SDK·ADB 재확인 | 실기기 설치·Depth 획득 실측 |
| `Frame` import 최소 수정 | OnNode API 연동 |
| 본 준비 문서 작성 | iOS / OnNode 본체 수정 |

관련: [ANDROID_BUILD_VALIDATION_REPORT.md](ANDROID_BUILD_VALIDATION_REPORT.md), [ENV_SURVEY.md](ENV_SURVEY.md)
