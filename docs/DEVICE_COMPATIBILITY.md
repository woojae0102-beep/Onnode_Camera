# Device Compatibility

## 원칙

- **모델명만으로 Depth 지원을 단정하지 않는다.**
- 런타임 Capability 검사 결과를 기록한다.
- ARCore 지원 ≠ Depth API 지원
- ARKit 지원 ≠ LiDAR Scene Depth 지원

## Android

| 검사 | API / 방법 |
|---|---|
| ARCore 가능 여부 | `ArCoreApk.checkAvailability` |
| Depth 모드 지원 | `session.isDepthModeSupported(AUTOMATIC)` |
| Depth 데이터 실제 획득 | `Frame.acquireDepthImage16Bits()` (NotYetAvailable 구분) |
| Play Services for AR | 설치/업데이트 필요 시 `ARCORE_INSTALL_REQUIRED` |

Depth Mode는 **지원될 때만** `Config.DepthMode.AUTOMATIC`으로 켠다.

## iOS

| 검사 | API / 방법 |
|---|---|
| ARKit World Tracking | `ARWorldTrackingConfiguration.isSupported` |
| Scene Depth | `supportsFrameSemantics(.sceneDepth)` |
| Smoothed Scene Depth | `supportsFrameSemantics(.smoothedSceneDepth)` |
| 실제 Depth | `ARFrame.sceneDepth` / `smoothedSceneDepth` nil 여부 |

LiDAR 미탑재 iPhone은 ARKit이 되어도 Scene Depth가 없을 수 있다.  
시뮬레이터에서 Depth가 제공된다고 가정하지 않는다.

## 본 호스트에서의 실기기 상태 (PHASE 2 조사일)

| 플랫폼 | 연결/식별 | 비고 |
|---|---|---|
| Android | **NOT TESTED** | ADB / Android SDK 미설치 → USB 기기 식별 불가 |
| iOS | **NOT TESTED** | macOS/Xcode 없음 → 실기기 빌드·연결 불가 |

실기기가 연결되면 앱 내 Capability 화면과 `test-results/` JSON으로 결과를 남긴다.
