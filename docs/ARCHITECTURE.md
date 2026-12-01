# Architecture — Dual Platform Depth PoC

## 목적

Android ARCore Depth API와 iOS ARKit Scene Depth를 **독립적으로** 획득하고, 공통 계약(`shared/measurement_contract.json`)으로 비교한다.

마커리스 골판지 박스에서 Depth / Pose / Tracking 안정성을 검증한다.  
L/W/H·CBM 계산은 **본 PoC 범위 밖**이다.

## 경계

```
[기존 OnNode Logistics OS]          [본 PoC — 완전 분리]
  FastAPI / Next / PG                 Desktop/OnNode_Dual_Platform_Depth_PoC
  ArUco measurement (유지)            android/ + ios/ + shared/
  UI / Design (변경 금지)             test-results/
         ✕ 연결 없음 (승인 전)
```

## 계층

| 계층 | Android | iOS | Shared |
|---|---|---|---|
| Capability | `CapabilityDetector` | `CapabilityDetector` | 상태 enum 공통 문서화 |
| Session | ARCore `Session` | ARKit `ARSession` | — |
| Depth | `acquireDepthImage16Bits` | `ARFrame.sceneDepth` / `smoothedSceneDepth` | — |
| Adapter | `MeasurementResultWriter` | `MeasurementResultWriter` | `measurement_contract.json` |
| UI (PoC only) | Camera + Depth overlay | Camera + Depth overlay | 디자인 독립 |

## 핵심 구분

1. **ARCore 지원 ≠ Depth 지원**
2. **ARKit 지원 ≠ LiDAR Scene Depth 지원**
3. **Depth Map 획득 ≠ 화물 치수 계산 성공**
4. Android Confidence와 iOS Confidence Map을 **동일 척도로 강제 변환하지 않음**

## 데이터 흐름

```
Camera Frame
    → Session (pose + tracking)
    → Depth Image / CVPixelBuffer
    → Stats (width, height, valid_pixel_ratio, timing)
    → MeasurementResultWriter → JSON (contract)
    → test-results/{android|ios}/
```

## 비목표 (PHASE 2)

- Point Cloud 정합 / 3D Bounding Box / L/W/H 제품 저장
- 클라우드 AI API 필수 의존
- OnNode DB/API/UI 통합
- PackageX / 외부 proprietary SDK
