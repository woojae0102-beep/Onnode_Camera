# PHASE 7-B — Android User Measurement App, Galaxy Validation Prep & APK Delivery

**작성일:** 2026-12-07  
**알고리즘 버전:** `phase7b-user-app-v1`  
**versionName:** `0.8.0-phase7b` / **versionCode:** `4`

---

## A. 저장소 및 Git

| 항목 | 값 | 태그 |
|---|---|---|
| Root | `C:\Users\YHE\Desktop\OnNode_Dual_Platform_Depth_PoC` | `[FACT]` |
| remote | `https://github.com/woojae0102-beep/Onnode_Camera.git` | `[FACT]` |
| Branch | `main` | `[FACT]` |
| 시작 HEAD | `888c1446e74f2c4602f5616457fd76445dad7c55` | `[FACT]` |
| 종료 HEAD | `888c1446e74f2c4602f5616457fd76445dad7c55` (커밋 요청 없음; working tree에 7-A~7-B) | `[FACT]` |
| 시작 버전 | `3` / `0.7.2-phase7a2` | `[FACT]` |
| 종료 버전 | `4` / `0.8.0-phase7b` | `[FACT]` |

### 주요 수정·추가 파일

- `ui/MainActivity.kt` — 사용자 가이드 / cm 치수 / Reset / Save 게이트 / Debug 토글
- `ui/UserStatusMapper.kt` — **신규** 사용자 문구 매핑
- `ui/DimensionDisplay.kt` — **신규** READY-only cm/CBM 표시
- `res/layout/activity_main.xml` — 기존 색·패널 유지, 사용자/Debug 영역 분리
- `res/values/strings.xml` — phase7b 문구·Reset/Debug
- `measure/MeasurementConfig.kt` — ALGORITHM_VERSION
- `app/build.gradle.kts` — versionCode 4
- `test/.../UserMeasurementUiTest.kt` — **신규**

Dimension Engine / TimestampGate / READY 조건 / 색상 테마 **재설계 없음**. `[FACT]`

---

## B. UI 변경

| 영역 | 내용 | 태그 |
|---|---|---|
| 카메라 | 기존 `GLSurfaceView` + `BackgroundRenderer` 유지, Heatmap alpha 0.28 | `[FACT]` |
| 사용자 안내 | `txtUserGuide` — MeasurementStatus/Tracking/Capability 매핑 | `[FACT]` |
| 진행 | `txtProgress` — 누적 프레임 / 최소 프레임 / 최근 포인트 (가짜 % 없음) | `[FACT]` |
| 치수 | `txtDims` — **READY + 현재 session** 만 cm / CBM | `[FACT]` |
| Reset | `다시 측정` → `startNewSession()` + UI 치수 클리어 | `[FACT]` |
| Save | READY·`canPersistFinalDimensions` 일 때만 활성 | `[FACT]` |
| Debug | 기본 숨김; `디버그 정보 보기`로 ARCore/Depth/측정 상세 | `[FACT]` |

색상(`poc_*`), 패널 배경, Heatmap 구조 유지. **Do not alter design** 준수. `[FACT]`

### cm 변환

- `cm = mm / 10`
- 표시: 소수 1자리 (HALF_UP via `round(cm×10)/10`)
- CBM: 엔진 `BoxDimensions.cbm` 그대로 (`%.4f`), UI 재계산 없음 `[FACT]`

---

## C. 카메라 및 Depth

기존 7-A~7-A.2 경로 유지:

```text
session.update() → BackgroundRenderer.draw → DepthAcquisition.acquire
→ ingest(TimestampGate same-Frame) → Worker measure → UI
```

| 항목 | 상태 | 태그 |
|---|---|---|
| Camera Rendering 코드 | BackgroundRenderer 재사용 | `[FACT]` |
| Galaxy 실영상 출력 | | `[DEVICE TEST REQUIRED]` |
| Depth 획득 | | `[DEVICE TEST REQUIRED]` |
| Timestamp Decision | Debug 패널 + Logcat `OnNodeDepthDiag` | `[FACT]` 코드 |

오류 구분(사용자 문구): ARCore 미지원/설치필요, Depth 미지원, 권한 거부, Session 오류, Tracking LOST. `[FACT]`

---

## D. Dimension Engine

| 항목 | 구현 | 태그 |
|---|---|---|
| 호출 경로 | ingest(GL) + 주기 measure(Worker, measureBusy) | `[FACT]` |
| measure 주기 | acceptedFrames≥minFrames 이고 8프레임마다, busy CAS | `[FACT]` |
| READY 조건 | 6.5 게이트 유지 (완화 없음) | `[FACT]` |
| W/L/H | READY dims → cm 표시 | `[FACT]` |
| CBM | 엔진 cbm | `[FACT]` |
| Save | `canPersistFinalDimensions` + sessionId | `[FACT]` |

---

## E. 안정성

| 항목 | 상태 | 태그 |
|---|---|---|
| Session Reset | `startNewSession` + displayed outcome clear | `[FACT]` |
| Tracking LOST | cloud invalidate + displayed outcome clear | `[FACT]` |
| Worker stale | sessionId / STALE_SESSION discard (7-A.1) | `[FACT]` |
| GL 중연산 | filter/unproject 락 밖; measure Worker | `[FACT]` |
| 실측 FPS/지연 | | `[NOT VERIFIED]` / `[DEVICE TEST REQUIRED]` |

---

## F. 테스트

| Suite | Tests | Fail |
|---|---|---|
| MeasurementMathTest | 9 | 0 |
| MeasurementReliabilityTest | 32 | 0 |
| FrameProvenanceIntegrityTest | 10 | 0 |
| UserMeasurementUiTest | 12 | 0 |
| **합계** | **63** | **0** |

`./gradlew :app:testDebugUnitTest` / `:app:assembleDebug` — **BUILD SUCCESSFUL** `[FACT]`

신규: READY/비READY 표시, 이전 session, stale, cm, CBM 일치, Reset, Tracking LOST persist 차단, Save 게이트, 사용자 문구. `[FACT]`

---

## G. APK

| 항목 | 값 | 태그 |
|---|---|---|
| 경로 | `apk-output/OnNodeDepthPoC-PHASE7B-debug.apk` | `[FACT]` |
| 크기 | 7,372,683 bytes | `[FACT]` |
| SHA-256 | `38940B70130697B828BD00675500D1D53465B5A9DBA984B48F838CC7B23A1BCB` | `[FACT]` |
| applicationId | `com.onnode.depthpoc` | `[FACT]` |
| versionCode / Name | `4` / `0.8.0-phase7b` | `[FACT]` aapt |

---

## H. 실기기 테스트 (Galaxy)

**Cursor는 Galaxy를 실행·설치하지 않음.** 아래는 모두 `[DEVICE TEST REQUIRED]`.

### 설치·실행 순서

1. USB 디버깅 또는 파일로 APK 복사: `apk-output/OnNodeDepthPoC-PHASE7B-debug.apk`
2. 설치: `adb install -r apk-output/OnNodeDepthPoC-PHASE7B-debug.apk` (또는 기기에서 설치)
3. **Google Play Services for AR** 설치 확인
4. 카메라 권한 허용
5. 앱 실행 → **카메라 배경 영상** 확인 (검은 화면이면 실패로 기록)
6. Depth Heatmap이 약하게 겹치는지 확인 (alpha 유지)
7. 안내 문구가 Tracking/Depth에 따라 바뀌는지 확인
8. 박스를 천천히 여러 면에서 비춤 → READY 시 **cm / CBM** 표시
9. **결과 저장** (READY일 때만 활성) → 성공/실패 Toast 확인
10. **다시 측정** → 치수 문구 초기화 후 다른 박스 재측정
11. (선택) Debug 토글 → Timestamp / frames / session 확인
12. Logcat: `adb logcat -s MainActivity:I OnNodeDepthDiag:I BackgroundRenderer:I`

### 체크리스트

| 항목 | 결과 |
|---|---|
| 앱 설치·실행 | `[DEVICE TEST REQUIRED]` |
| 카메라 영상 | `[DEVICE TEST REQUIRED]` |
| Depth 획득 | `[DEVICE TEST REQUIRED]` |
| READY 도달 | `[DEVICE TEST REQUIRED]` |
| W/L/H·CBM 표시 | `[DEVICE TEST REQUIRED]` |
| Reset 후 재측정 | `[DEVICE TEST REQUIRED]` |

---

## I. 박스 측정 결과 (양식)

실측 전 — **빈 기록**. 오차 공식:  
`절대오차(mm) = 앱(mm) − 실측(mm)` · `오차율(%) = |절대오차| / 실측 × 100` (실측≠0).

### Box A (소형)

| 항목 | 값 |
|---|---|
| 실측 W/L/H (mm) | |
| 앱 W/L/H (mm) | |
| 축별 오차(mm) / 오차율(%) | |
| 실측 CBM / 앱 CBM / 오차 | |
| READY / 소요시간 / 시도횟수 | |
| 조명·표면 / 실패사유 | |

### Box B (중형)

| 항목 | 값 |
|---|---|
| 실측 W/L/H (mm) | |
| 앱 W/L/H (mm) | |
| 축별 오차(mm) / 오차율(%) | |
| 실측 CBM / 앱 CBM / 오차 | |
| READY / 소요시간 / 시도횟수 | |
| 조명·표면 / 실패사유 | |

### Box C (대형)

| 항목 | 값 |
|---|---|
| 실측 W/L/H (mm) | |
| 앱 W/L/H (mm) | |
| 축별 오차(mm) / 오차율(%) | |
| 실측 CBM / 앱 CBM / 오차 | |
| READY / 소요시간 / 시도횟수 | |
| 조명·표면 / 실패사유 | |

정확도 합격 판정: **이번 단계에서 수행하지 않음** `[NOT VERIFIED]`.

---

## J. 최종 판정

| 구분 | 상태 |
|---|---|
| 코드 구현 | **완료** `[FACT]` |
| 자동 테스트 | **완료** 63/63 `[FACT]` |
| APK 빌드 | **완료** `[FACT]` |
| 실기기 검증 | **미완료** `[DEVICE TEST REQUIRED]` |
| 정확도 검증 | **미완료** `[NOT VERIFIED]` |

### 남은 문제 / 다음 조치

1. Galaxy에 PHASE7B APK 설치 후 H절 체크리스트 수행
2. Box A/B/C 줄자 실측 후 I절 표 기입
3. 실패 시 Logcat(`OnNodeDepthDiag`)·Debug 패널의 Timestamp Decision / Reject Reason 첨부

**PHASE 7-B 코드·APK 작업 완료. 실기기·정확도는 사용자 검증 대기.**
