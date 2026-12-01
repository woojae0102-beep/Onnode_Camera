# PHASE 2 Report — Dual Platform Markerless Depth PoC

경로: `C:\Users\YHE\Desktop\OnNode_Dual_Platform_Depth_PoC`  
(기존 OnNode 저장소 **외부**)

---

## A. 개발 환경

| 항목 | 상태 |
|---|---|
| Windows | 10.0.19045 — 사용 중 |
| macOS | **없음** |
| Android Studio | **미설치** |
| Xcode | **없음 (Windows)** |
| JDK | **미검출** |
| Android SDK / ADB | **미설치** |
| Kotlin (프로젝트) | 앱 소스에 사용 |
| Swift (프로젝트) | 앱 소스에 사용 — 호스트 빌드 불가 |

상세: [ENV_SURVEY.md](ENV_SURVEY.md)

---

## B. Android 기기 결과

| 항목 | 결과 |
|---|---|
| 제조사 / 모델 | **NOT TESTED** (ADB 없음) |
| Android 버전 | NOT TESTED |
| ARCore / Depth 지원 | 런타임 검사 코드 구현, 실기기 미실행 |
| Depth 획득 | NOT TESTED |
| Tracking | NOT TESTED |

구현 API: `Session` + `Config.DepthMode.AUTOMATIC`(지원 시), `Frame.acquireDepthImage16Bits()`, 진단용 raw/confidence 시도, Camera Pose, Depth overlay, contract JSON 저장.

---

## C. iOS 기기 결과

| 항목 | 결과 |
|---|---|
| iPhone 모델 | **NOT TESTED** |
| iOS 버전 | NOT TESTED |
| LiDAR / Scene Depth / Smoothed | 런타임 `supportsFrameSemantics` 검사 코드 구현, 실기기 미실행 |
| Depth 획득 | NOT TESTED — **빌드 성공으로 보고하지 않음** |
| Tracking | NOT TESTED |

구현 API: `ARWorldTrackingConfiguration`, `.sceneDepth` / `.smoothedSceneDepth`, `ARFrame` depthMap + confidenceMap, camera transform/intrinsics, heatmap overlay, contract JSON 저장.

---

## D. 실제 구현 기능

### 생성된 주요 파일

- `android/` — Kotlin ARCore Depth PoC 앱
- `ios/OnNodeDepthPoC/` — Swift ARKit Depth PoC + `OnNodeDepthPoC.xcodeproj`
- `shared/measurement_contract.json`, `shared/test_schema.json`
- `docs/*`, `test-results/**`

### 기능 체크

| 기능 | Android | iOS |
|---|---|---|
| Camera / AR Preview | GLSurfaceView + Session | ARSCNView + ARSession |
| Depth Map Preview | DepthOverlayView | DepthHeatmapOverlay |
| Capability Detection | CapabilityDetector | CapabilityDetector |
| Tracking Diagnostics | UI + JSON | UI + JSON |
| 로그/결과 저장 | app external files JSON | Documents/test-results JSON |

---

## E. 테스트 결과

무마커 박스 TEST A–E: **전부 NOT TESTED** (실기기·툴체인 부재).  
비교 스캐폴드: `test-results/comparison/run_2026-11-25.json`

---

## F. 기술적 문제점 (현재 호스트)

| 이슈 | 영향 |
|---|---|
| Android Studio/SDK/JDK 없음 | APK 빌드·ADB 기기 식별 불가 |
| macOS/Xcode 없음 | iOS 빌드·LiDAR 실측 불가 |
| 실기기 Depth 미실행 | Hole/표면/거리/발열 데이터 없음 |

(코드 설계상 예상되는 현장 이슈 — Depth hole, tracking loss, 표면/거리 품질, FPS, 발열 — 은 실측 후 갱신)

---

## G. 성공 기준 (Gates)

| Gate | Status | Notes |
|---|---|---|
| A 개발 환경 | **PARTIAL** | Windows 조사 완료; Android 툴체인·Mac 미비 |
| B Android | **NOT TESTED** | 소스 완료, 빌드/Depth 실측 없음 |
| C iOS | **NOT TESTED** | 소스+xcodeproj 완료, 빌드 성공 주장 안 함 |
| D 무마커 박스 | **NOT TESTED** | 프로토콜만 준비 |
| E 플랫폼 비교 | **PARTIAL** | 공통 규격·비교 뼈대 완료, 실측 비교 없음 |

한쪽만 성공해도 결과는 플랫폼별로 보존하는 구조임.

---

## H. 다음 단계

1. Windows에 Android Studio + JDK 17 + SDK 설치 → ARCore Depth 지원 폰으로 Gate B/D  
2. Mac + Xcode + (가능하면 LiDAR iPhone)으로 Gate C/D  
3. 동일 박스로 결과 JSON 수집 후 Gate E 완성  
4. 승인 후: Point Cloud / 다중 프레임 정합 / 3D BBox / L/W/H 후보 검증  
5. 승인 전 OnNode 본편 통합 금지

---

## I. OnNode 영향

| 항목 | 변경 |
|---|---|
| 기존 OnNode 코드 | **0** (본 PoC는 Desktop 형제 폴더만 기록) |
| DB | 0 |
| API | 0 |
| UI / Design | 0 |
| ArUco 측정 코드 | 미수정 |
| Git (OnNode 저장소에 의한 PoC 커밋) | PoC는 OnNode 밖에 생성 — OnNode 워킹트리에 PHASE 2 파일 추가 없음 |

> 참고: OnNode 워킹트리에는 **이전 작업의 기존 변경**이 이미 있을 수 있으나, 본 PHASE 2 작업으로 OnNode 내부 파일을 추가/수정하지 않았다.
