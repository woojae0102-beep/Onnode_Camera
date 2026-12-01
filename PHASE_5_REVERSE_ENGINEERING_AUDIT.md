# PHASE 5 — Reverse Engineering & Technical Audit

**대상:** `C:\Users\YHE\Desktop\OnNode_Dual_Platform_Depth_PoC`  
**Android:** `android\`  
**APK:** `apk-output\OnNodeDepthPoC-debug.apk`  
**검수일:** 2026-11-30  
**성격:** 읽기 전용 분석·감사용. **원본 소스/Gradle/Manifest/APK 미수정.**  
**구분 원칙:** 소스에 존재 ≠ APK에 포함 ≠ 실기기 검증됨

---

## 분석 도구 가용성

| 도구 | 상태 | 사용 여부 |
|---|---|---|
| Android SDK `aapt` / `aapt2` (build-tools 36.0.0) | **설치됨** | APK badging / permissions |
| ZIP 추출 (`System.IO.Compression`) | 사용 가능 | APK 내부 구조 |
| DEX ASCII/UTF-16 문자열 검색 | 사용 가능 | 클래스·심볼 존재 확인 |
| `apkanalyzer` | **미설치** (cmdline-tools 없음) | 미사용 |
| JADX | **미설치** | 미사용 — 사전 승인 없이 미설치 |
| APKTool | **미설치** | 미사용 |

임시 추출 경로(원본 비변경):  
`C:\Users\YHE\AppData\Local\Temp\OnNodeDepthPoC_apk_audit_20261130`

---

## 1. Executive Summary

현재 PoC는 **ARCore Depth 프레임 획득·시각화·메타데이터 JSON 저장**까지 소스와 Debug APK에 구현되어 있다.  
**화물 박스 인식, W/L/H, CBM, OnNode API 연동은 미구현**이다 (`lwh_computed=false` 고정).

| 사실 유형 | 결론 |
|---|---|
| 소스 | Depth AUTOMATIC + `acquireDepthImage16Bits()` + Heatmap + contract JSON writer 존재 |
| APK | 동일 클래스 심볼·ARCore native `.so`·`debuggable=true` Debug APK 확인. SHA-256이 Gradle 산출물과 **일치** |
| 실기기 | Depth 취득·Heatmap·JSON 저장 **NOT VERIFIED** (이번 검수에서 기기 실행 없음) |

**가장 중요한 결론:** APK는 현재 소스 기준으로 **정상 빌드·반영**된 것으로 정적 증거상 판단된다. 그러나 **박스 치수 측정 앱이 아니며**, Depth 성공만으로 W/L/H를 주장할 수 없다. 다음 우선순위는 **실기기 Depth 검증**이다.

---

## 2. 프로젝트 구조 분석

### 2.1 디렉터리 (PoC 루트)

```
OnNode_Dual_Platform_Depth_PoC/
  android/                 # Kotlin ARCore 앱
  ios/                     # Swift ARKit (이번 감사는 Android 중심, iOS 수정 없음)
  shared/                  # measurement_contract.json, test_schema.json
  docs/                    # 환경·프로토콜·이전 보고서
  test-results/            # 실기기 JSON 없음; comparison 스캐폴드만
  apk-output/              # OnNodeDepthPoC-debug.apk
  build_apk.bat
  SIMPLE_TEST_GUIDE.md
```

### 2.2 Android 모듈

단일 모듈 `:app` (`settings.gradle.kts`).  
패키지: `com.onnode.depthpoc` → `ar` / `data` / `ui`.

### 2.3 핵심 파일 검수표

| 파일 경로 | 역할 | 주요 클래스 | 주요 메서드 | 연결 | 검수 |
|---|---|---|---|---|---|
| `ui/MainActivity.kt` | 진입점, 권한, UI 상태, 저장 버튼 | `MainActivity` | `onCreate`, `handleFrame`, `saveResult`, `formatCapability` | → SessionManager, Writer, Overlay | 정상 |
| `ui/DepthOverlayView.kt` | Heatmap 렌더 | `DepthOverlayView` | `updateDepth`, `onDraw` | ← MainActivity | 정상 |
| `ar/ArCoreSessionManager.kt` | Session 생명주기, 프레임 루프 | `ArCoreSessionManager` | `tryEnsureSession`, `onDrawFrame`, `onResume/Pause/close` | → CapabilityDetector, DepthAcquisition | 주의 (아래) |
| `ar/CapabilityDetector.kt` | ARCore/Depth 지원 검사 | `CapabilityDetector` | `checkArCoreAvailability`, `checkDepthSupport`, `buildReport` | ← SessionManager | 정상 |
| `ar/CapabilityState.kt` | Flag/Report DTO | `CapabilityFlag`, `CapabilityReport` | `summaryLine` | 전역 | 정상 |
| `ar/DepthAcquisition.kt` | Depth16 획득·viz | `DepthAcquisition` | `acquire`, `depthToColor`, `poseOf` | ← SessionManager | 정상(단위 문서화됨) |
| `ar/DepthFrameStats.kt` | 프레임 통계 DTO | `DepthFrameStats`, `CameraPoseSnapshot` | — | → Writer | 정상 |
| `data/MeasurementContract.kt` | JSON DTO | `MeasurementResult` 등 | — | ↔ shared contract | 정상 |
| `data/MeasurementResultWriter.kt` | JSON 빌드/저장 | `MeasurementResultWriter` | `build`, `writeToAppFiles` | ← MainActivity | 주의 (intrinsics null, depth raw 미저장) |
| `AndroidManifest.xml` | 권한·ARCore required | — | — | APK와 일치 | 주의 (INTERNET 미사용, system icon) |
| `app/build.gradle.kts` | SDK/의존성 | — | ARCore 1.47.0 | APK native 반영 | 정상 |
| `shared/measurement_contract.json` | 공통 스키마 | — | `lwh_computed: const false` | Writer 미러 | 정상 |
| 단위 테스트 | — | — | — | **없음** | 문제(부재) |

---

## 3. 소스코드 역분석 결과

### 3.1 런타임 흐름 (구현된 단계만)

| # | 단계 | 구현 | 호출 |
|---|---|---|---|
| 1 | 앱 실행 | 구현 | `MainActivity.onCreate` |
| 2 | 카메라 권한 | 구현 | `ensureCameraPermission` / `onRequestPermissionsResult` |
| 3 | ARCore 가용성 | 구현 | `ArCoreApk.checkAvailability` / `requestInstall` (`tryEnsureSession`) |
| 4 | Session 생성 | 구현 | `Session(activity)` + `configure` |
| 5 | 카메라 텍스처 연결 | 구현 | `GL_TEXTURE_EXTERNAL_OES` + `setCameraTextureName` |
| 6 | Tracking 확인 | 구현 | `frame.camera.trackingState` |
| 7 | DepthMode | 구현 | 지원 시 `Config.DepthMode.AUTOMATIC`, 아니면 `DISABLED` |
| 8 | Depth 이미지 획득 | 구현 | `Frame.acquireDepthImage16Bits()` |
| 9 | Depth 처리 | 구현 | rowStride 인식 short 읽기, valid 비율, viz ARGB |
| 10 | Heatmap | 구현 | `DepthOverlayView.updateDepth` |
| 11 | JSON 생성 | 구현 | `MeasurementResultWriter.build` (메타데이터; **풀 Depth 맵 미포함**) |
| 12 | 결과 저장 | 구현 | `getExternalFilesDir/test-results/*.json` |
| — | 박스 검출 / W/L/H / CBM / API 업로드 | **미구현** | — |

### 3.2 데이터 흐름 (Depth)

**확인된 사실 (소스 근거):**

- 호출: `frame.acquireDepthImage16Bits()` (`DepthAcquisition.kt` L60)
- 형식 표기: 코드가 `DEPTH16_MM`으로 기록; 주석·공식 ARCore Depth API에 따라 **uint16 밀리미터**로 취급
- 접근: `planes[0].buffer` → `asShortBuffer()`, `rowStride`(bytes)/2, `pixelStride`/2
- 유효 픽셀: `mm > 0`이면 valid; 0은 invalid로 어두운 색
- 해제: `finally { depthImage?.close() }` — **정적상 누수 방지 구현됨**
- Pose: `camera.pose` tx/ty/tz, qx..qw, `toMatrix` 16 floats
- Tracking ≠ TRACKING이면 Depth 미청구, `errorCode=TRACKING_LOST`
- Heatmap: **원본 mm를 200..4000으로 클램프 후 정규화 색상** — 표시용이며 절대 스케일 UI가 아님
- `includeDiagnostics=false`로 호출 (`ArCoreSessionManager` L193) → 런타임 경로에서 raw/confidence **시도 안 함** (Writer의 해당 플래그는 항상 false에 가까움)

**실기기에서 관측되지 않은 값:** 실제 width/height/stride/유효비율 — **NOT VERIFIED**

### 3.3 아키텍처 요약

```
MainActivity
  ├─ GLSurfaceView + ArCoreSessionManager (Renderer)
  │     ├─ CapabilityDetector
  │     └─ DepthAcquisition → DepthFrameStats + vizArgb
  ├─ DepthOverlayView (heatmap)
  └─ MeasurementResultWriter → JSON file
```

단방향 PoC 구조. 네트워크 클라이언트·Repository·DI 없음.

---

## 4. APK 역공학 결과

### 4.1 APK 기본 정보 (실측)

| 항목 | 값 |
|---|---|
| 존재 | 예 |
| 경로 | `apk-output\OnNodeDepthPoC-debug.apk` |
| 크기 | 7,267,957 bytes |
| SHA-256 | `D5164F90222ED70B67A74A4728B9130E232485659BEC1C34EADC436F64DB5509` |
| Gradle 산출물 해시 | **동일** (`android\app\build\outputs\apk\debug\app-debug.apk`) |
| Package / applicationId | `com.onnode.depthpoc` |
| versionName / versionCode | `0.1.0-phase2` / `1` |
| minSdk / targetSdk / compileSdk | 24 / 35 / 35 |
| Label | OnNode Depth PoC |
| debuggable | **true** (merged manifest) |
| 권한 | `CAMERA`, `INTERNET`, (+ androidx dynamic receiver 권한) |
| ARCore meta | `com.google.ar.core=required` (merged) |
| Native | `libarcore_sdk_c.so`, `libarcore_sdk_jni.so` (arm64-v8a, armeabi-v7a, x86, x86_64) |
| DEX | `classes.dex` … `classes7.dex` |
| 빌드 시각 | 2026-11-30 12:24:54 |

`aapt dump badging`은 `@android:drawable/ic_menu_camera` 아이콘 때문에 경고/부분 오류를 냈으나, package/sdk/permissions는 추출됨.

### 4.2 DEX 심볼 (소스↔APK)

다음 문자열이 APK DEX에서 확인됨:

- `com/onnode/depthpoc` (classes2+)
- `MainActivity`, `ArCoreSessionManager`, `DepthAcquisition`, `DepthOverlayView`
- `MeasurementResultWriter`, `CapabilityDetector`
- `acquireDepthImage16Bits`, `DEPTH16_MM`, `ARCORE_DEPTH`, `lwh_computed`

→ **현재 앱 패키지 클래스가 APK에 포함**된 정적 증거. JADX 미사용으로 바이트코드 라인 단위 동등성은 완전 증명 불가하나, **오래된 다른 앱 코드로 보기 어렵다** (빌드 산출물 해시 일치 + 클래스명 일치).

### 4.3 의존성 반영

META-INF version 파일: AndroidX, Material, kotlinx-coroutines 등.  
ARCore native libs 패키징 확인 (빌드 로그의 strip 경고와 일치).

### 4.4 소스 vs APK

| 질문 | 판정 |
|---|---|
| 현재 소스가 APK에 반영되었는가? | **예 (정적·해시 근거)** |
| 클래스 일치? | **주요 클래스 심볼 일치** |
| 오래된 코드 혼입 가능성? | **낮음** (동일 SHA, 동일 빌드 시각) |
| 소스에만 있고 APK에 없는 앱 기능? | **단위 테스트 없음**; 앱 기능은 DEX에 존재 |
| JADX 디컴파일 라인 비교 | **분석 불가** (도구 미설치, 미승인) |

---

## 5. ARCore Depth API 검수

### 5.1 초기화 — CONDITIONAL PASS (소스 기준)

**양호**

- `checkAvailability` / `requestInstall`
- Session 단일 생성 가드 (`if (session != null) return`)
- `onPause` pause, `onDestroy` → `close()` + null
- `CameraNotAvailableException` / `UnavailableException` 처리

**주의 (정적)**

- 권한 거부 후에도 Session 시도 가능 (권한과 Session 시작 순서 느슨)
- `defaultDisplay` deprecated 사용 (컴파일 경고)
- 아이콘이 시스템 drawable — 일부 도구/스토어에서 문제 가능

### 5.2 Depth API — PASS (소스 구조) / NOT VERIFIED (기기)

- `isDepthModeSupported(AUTOMATIC)` 후 AUTOMATIC 설정
- 미지원 시 DISABLED + `DEPTH_UNSUPPORTED` 프레임 보고
- `acquireDepthImage16Bits` + `close()`
- `NotYetAvailableException` → `DEPTH_DATA_UNAVAILABLE`
- Depth 미지원 기기: 앱 크래시 유도 없이 실패 카운트/문구 경로 존재 (**기기 미검증**)

### 5.3 Tracking — PASS (소스) / NOT VERIFIED (기기)

- TRACKING일 때만 Depth 획득
- STOPPED 시 early return
- PAUSED/기타 → TRACKING_LOST 계열 에러코드
- Pose는 Tracking 실패 시에도 일부 경로에서 수집

Tracking 정상 ≠ 치수 정확도 — **명시적으로 동의.**

### 5.4 Heatmap — PASS (소스: 실거리 기반 viz) / NOT VERIFIED (기기)

- 원본 mm 사용 후 시각용 정규화 (`depthToColor`)
- invalid(0) 별도 색
- Depth 해상도 비트맵을 View에 stretch — **좌표 정밀 정렬/카메라 오버레이 warp 없음**
- 매 프레임 `Bitmap.createBitmap` — **성능·GC 부하 위험 (MEDIUM, 정적)**

---

## 6. 실제 박스 치수 측정 가능성

### 6.1 구현 수준

| 기능 | 분류 |
|---|---|
| 화물 박스 인식 | **미구현** |
| 박스 영역 분리 | **미구현** |
| 모서리/평면/방향 추정 | **미구현** |
| W / L / H 측정 | **미구현** |
| CBM 계산 | **미구현** |
| Multi-frame 정합 | **미구현** (카운트만 존재) |
| 측정 신뢰도 점수 | **미구현** (valid_pixel_ratio 메타만) |
| Depth 획득 | **구현 완료 (소스/APK)** — 기기 **미검증** |
| Pose 메타 | **구현 완료 (소스/APK)** |
| Intrinsics | **미구현** (`camera_intrinsics = null`) |

### 6.2 절대 치수 계산 가능성 (분석)

**가능하려면 최소 필요 (현재 부재):**

1. 신뢰할 수 있는 Depth(mm) + **카메라 intrinsics**
2. 박스 영역/평면/직교 치수 추정 알고리즘
3. 다중 프레임 안정화 및 오류 모델
4. 실측 캘리브레이션·기기별 검증

현재는 Depth 맵을 **디스크에 저장하지도 않음** (JSON은 요약 메타만).  
`depthMmSample`(최대 64)도 Writer가 **직렬화하지 않음**.

**정확도 수치(±mm 등): 제시하지 않음** — 미검증.

### 6.3 향후 방식 비교 (예상치 — 미검증)

| 방식 | 난이도 | 호환성 | 안정성 | 연산 | 기간(예상) | OnNode 적합성 |
|---|---|---|---|---|---|---|
| Depth만 (단일 프레임) | 중간 | Depth 지원 기기만 | 낮~중 | 중 | 중 | 조건부 |
| Depth + Multi-frame | 높음 | 동일 | 중 | 중~고 | 중~장 | 적합(조건부) |
| Depth + Point Cloud | 높음 | 동일 | 중~고 | 고 | 장 | 조건부 |
| RGB 객체인식 보조 | 높음 | 넓음(보조) | 모델 의존 | 고 | 장 | 조건부 |
| Depth + Vision 하이브리드 | 높음 | Depth 기기 | 상대적 최고 기대 | 고 | 장 | **적합(장기)** |

---

## 7. OnNode PWA 연동 가능성

### 7.1 JSON (소스)

- 위치: `Context.getExternalFilesDir(null)/test-results/{test_id}.json`
- 스키마: `shared/measurement_contract.json` 미러
- 포함: device, depth flags, pose, tracking, counts, error_code, `lwh_computed=false`
- **미포함:** 풀 depth 버퍼, Package ID, Tenant ID, Measurement ID, auth, W/L/H

실기기 저장 샘플: **없음** (`test-results/android` README만 NOT TESTED).

### 7.2 연동 흐름 적합성

| 항목 | 판정 |
|---|---|
| 현재 JSON이 PWA→승인 흐름에 바로 적합한가? | **아니오** — capability probe용 |
| Package ID 전달 | **미구현** |
| Tenant ID 안전 처리 | **미구현** |
| Measurement ID 연결 | **미구현** |
| 중복 제출 방지 | **미구현** |
| 기기 정보 | **부분** (Build.* ) |
| 신뢰도 | **부분** (valid_pixel_ratio 등) |
| 실패/재측정 | **부분** (error_code, 수동 재실행) |
| FastAPI 업로드 | **미구현** (`INTERNET` 권한만 있고 클라이언트 없음) |

**권장 원칙 (유지):** 앱이 Package 최종 치수를 확정하지 말 것. Measurement/Revision/승인 유지. 토큰 하드코딩·JSON 평문 시크릿 금지.

**지금부터 준비:** contract에 `package_id`/`measurement_draft_id` 등 **논-시크릿 상관 ID** 필드 확장 설계, App Link/Custom Tab 핸드오프, 서버 측 draft 수신 API — **구현은 후속 PHASE**.

---

## 8. 보안 및 안정성

| 이슈 | 심각도 | 근거 |
|---|---|---|
| Debug APK (`debuggable=true`) | HIGH (배포 시) | PoC 사이드로드용으로는 예상됨. 스토어/현장 배포 부적합 |
| `INTERNET` 권한 있으나 미사용 | LOW | 공격면 불필요 확대 |
| 외부 앱 전용 저장소 JSON | LOW~MED | 민감 화물 데이터 시 암호화·접근통제 필요 (현재 치수 없음) |
| Depth `close()` | 양호 (정적) | finally close |
| 매 프레임 Bitmap 생성 | MEDIUM | GC/프레임 드롭 가능 |
| Session close | 양호 (정적) | onDestroy |
| 시스템 아이콘 참조 | LOW | aapt/스토어 이슈 가능 |
| 시크릿 하드코딩 | 없음 (정적 검색 범위) | — |

실기기 크래시/누수: **NOT VERIFIED**

---

## 9. 문제점 목록

### CRITICAL
*(현재 소스만으로는 치명적 크래시 결함으로 단정할 CRITICAL 없음. 실기기 미검증이 최대 리스크.)*

### HIGH

| ID | 내용 | 위치 | 영향 | 확인 | 권장 |
|---|---|---|---|---|---|
| H1 | 실기기 Depth 미검증 | — | Depth/ARCore 실사용 불명 | 갤럭시 설치·실행 | STEP 2 기기 검증 |
| H2 | Debug 서명·debuggable | merged manifest / debug APK | 배포 보안 | aapt/manifest | 배포 시 release+minify 정책 |
| H3 | W/L/H 미구현을 성공으로 오인할 UI 리스크 | 문서/교육 | 잘못된 업무 판단 | 코드 `lwh_computed=false` | 가이드·교육 유지 |

### MEDIUM

| ID | 내용 | 위치 | 영향 | 권장 |
|---|---|---|---|---|
| M1 | `camera_intrinsics` 항상 null | `MeasurementResultWriter.kt` L58 | 3D 역투영 불가 | Intrinsics 수집 추가 |
| M2 | `includeDiagnostics=false` | `ArCoreSessionManager.kt` L193 | confidence/raw 메타 공허 | 저장 시 1회 true 또는 별도 프로브 |
| M3 | 매 프레임 full Bitmap | `DepthOverlayView` / Acquisition | 성능 | 재사용 비트맵/다운샘플 |
| M4 | Depth 맵 JSON 미저장 | Writer | 오프라인 재분석 불가 | 선택적 압축 저장 |
| M5 | 미사용 `ShortBuffer.allocate` | `DepthAcquisition.kt` L67 | 불필요 할당 | 정리 (후속) |
| M6 | 권한과 Session 시작 경쟁 | `MainActivity` | 초기 오류 문구 | 권한 grant 후 resume |

### LOW / INFO

| ID | 내용 | 위치 |
|---|---|---|
| L1 | INTERNET 권한 미사용 | Manifest |
| L2 | `@android:drawable/ic_menu_camera` | Manifest |
| L3 | deprecated `defaultDisplay` | SessionManager L152 |
| I1 | 단위 테스트 부재 | android/ |
| I2 | JADX 미설치로 바이트코드 정밀 비교 불가 | 도구 |
| I3 | iOS는 별도 트랙 — 본 보고서 Android 중심 | ios/ |

---

## 10. 다음 개발 단계 제안

| Step | 내용 | 난이도 | 선행 |
|---|---|---|---|
| **1** | 정적 이슈 정리 (intrinsics, 권한 순서, Bitmap, INTERNET) | 낮음 | 없음 |
| **2** | 실기기 ARCore/Depth/Heatmap/JSON 검증 | 낮~중 | Depth 지원 Galaxy, AR 서비스 |
| **3** | Depth 품질 계측 (거리별 valid ratio, 안정성) | 중 | Step 2 |
| **4** | 박스 영역·평면 검출 | 높음 | Step 2–3 |
| **5** | W/L/H 계산 | 높음 | Step 4 + intrinsics |
| **6** | Multi-frame 안정화 | 높음 | Step 5 |
| **7** | JSON 표준화 (package/measurement 상관 ID, 치수 draft) | 중 | 스키마 합의 |
| **8** | OnNode PWA·FastAPI 연동 (승인 유지) | 중~높 | Step 7, 보안 설계 |

권장 즉시 순서: **2 → 1(병행) → 3 → 4…**  
아키텍처는 **Companion App 유지가 적합**. 전면 재작성보다 Depth 파이프라인 위에 측정 모듈 추가가 합리적.

---

## 11. 최종 판정

| 검수 영역 | 판정 |
|---|---|
| 프로젝트 구조 | **PASS** |
| Kotlin 코드 구조 | **PASS** |
| APK 빌드 결과 | **PASS** |
| APK 내부 구성 | **PASS** |
| ARCore 초기화 | **CONDITIONAL PASS** (소스 OK, 기기 NV) |
| Depth API 구현 | **CONDITIONAL PASS** (소스 OK, 기기 NV) |
| Tracking 처리 | **CONDITIONAL PASS** |
| Heatmap 구현 | **CONDITIONAL PASS** |
| JSON 데이터 생성 | **CONDITIONAL PASS** (스키마 OK, 기기 샘플 NV) |
| 실제 박스 인식 | **FAIL** (미구현) |
| W/L/H 계산 | **FAIL** (미구현) |
| CBM 계산 | **FAIL** (미구현) |
| OnNode 연동 가능성 | **CONDITIONAL PASS** (방향 OK, 연동 코드 없음) |
| 실제 기기 검증 | **NOT VERIFIED** |

### 핵심 질문 답변

1. **어디까지 구현?**  
   ARCore Session, Depth AUTOMATIC, Depth16 획득·close, Pose, Heatmap, capability/tracking UI, contract JSON 로컬 저장. **박스/치수/CBM/API 없음.**

2. **APK에 소스 반영?**  
   **예 (정적).** SHA-256 일치 + DEX 심볼 일치. JADX 라인 비교는 미실시.

3. **Depth 수집 준비?**  
   **코드·APK 준비됨.** 실기기 취득은 **미검증** → 설치·실행 필요.

4. **현재로 W/L/H 가능?**  
   **아니오.**

5. **가장 먼저?**  
   **실기기 Depth 검증(STEP 2)** + intrinsics 수집 준비.

6. **아키텍처 유지?**  
   **유지 권장** (Companion Depth PoC → 측정 모듈 확장). ERP 네이티브 전환 불필요.

7. **PWA 연동 준비?**  
   contract에 상관 ID 확장, 업로드 API·승인 흐름 설계, 시크릿/최종확정 금지. 앱 내 토큰 하드코딩 금지.

---

## 부록 G — 검증 상태 & 실기기 체크리스트

| 항목 | 상태 |
|---|---|
| 빌드 검증 | **완료** (BUILD SUCCESSFUL, 본 보고서 전제) |
| APK 정적 분석 | **완료** (aapt + unzip + DEX 문자열) |
| 에뮬레이터 | **NOT VERIFIED** / Depth에 비권장 |
| 실기기 설치·실행 | **NOT VERIFIED** |
| ARCore / Depth / Heatmap / JSON 실측 | **NOT VERIFIED** |
| 박스 치수 | **미구현** |

**체크리스트**

1. APK 설치, 카메라 허용, Play Services for AR  
2. `ARCore 지원: 지원`, `Depth API 지원: 지원`  
3. `Tracking: 정상`, `Depth 데이터: 획득 성공`, Heatmap 갱신  
4. 결과 저장 → JSON에 `depth_available: true`, `lwh_computed: false`  
5. Depth 미지원 기기에서 크래시 없이 실패 문구  
6. 결과를 `test-results/android/`에 보관

---

## 변경 파일 보고

| 파일 | 변경 |
|---|---|
| `PHASE_5_REVERSE_ENGINEERING_AUDIT.md` | **신규 생성** (본 보고서) |
| 기타 프로젝트 원본 (Kotlin/Gradle/Manifest/APK/iOS/OnNode) | **변경 없음** |
| 임시 APK 추출 | `%LOCALAPPDATA%\Temp\OnNodeDepthPoC_apk_audit_20261130` (원본 외) |

**원본 APK SHA-256 (변경 없음 확인용):**  
`D5164F90222ED70B67A74A4728B9130E232485659BEC1C34EADC436F64DB5509`
