# iOS — ARKit Scene Depth PoC

Swift + ARKit. **macOS + Xcode 필수.** Windows에서는 빌드할 수 없다.

## 요구 사항

- macOS + Xcode 15+
- 실기기 iPhone (Scene Depth 검증은 LiDAR 기종 권장)
- Apple Developer 서명
- 카메라 권한

## 열기

1. Mac에서 `OnNodeDepthPoC.xcodeproj` 열기
2. Signing Team 설정 (`DEVELOPMENT_TEAM`)
3. 실기기 선택 후 Run  
4. 시뮬레이터 Depth 성공으로 보고하지 말 것

## 동작

- `supportsFrameSemantics(.sceneDepth / .smoothedSceneDepth)`
- 지원 시에만 frameSemantics 삽입
- `ARFrame.sceneDepth` nil → 획득 실패로 처리
- confidenceMap은 platform_native 히스토그램으로만 보존
- Documents/test-results JSON

## 주의

- 본 PHASE 2 Windows 호스트에서는 **빌드·실행하지 않음**
- Depth 획득 ≠ L/W/H
