# OnNode Dual Platform Depth PoC

**PHASE 2** — Markerless Depth Acquisition 검증 (Android ARCore + iOS ARKit / LiDAR)

이 프로젝트는 OnNode Logistics OS와 **완전히 분리**된 기술 검증 PoC입니다.  
경로: `Desktop/OnNode_Dual_Platform_Depth_PoC` (OnNode 저장소 밖)

- 기존 OnNode DB / API / UI / ArUco / Design을 수정하지 않습니다.
- 화물에 마커를 부착하지 않습니다.
- Depth 획득 ≠ L/W/H 측정 성공으로 취급하지 않습니다.
- ±5mm / ±1cm / 현장급 정확도를 이번 단계에서 보장하지 않습니다.

## 디렉터리

```
OnNode_Dual_Platform_Depth_PoC/
  README.md
  docs/
  android/          # Kotlin + ARCore Depth API
  ios/              # Swift + ARKit Scene Depth
  shared/           # 공통 결과 규격
  test-results/     # 실기기 테스트 결과
```

## 현재 환경 상태 (2026-11-25 조사)

| 항목 | 상태 |
|---|---|
| Host OS | Windows 10 10.0.19045 |
| Android Studio / JDK / SDK / ADB | **미설치** |
| macOS / Xcode | **없음** |
| Android 실기기 Depth | **NOT TESTED** |
| iOS 실기기 Depth | **NOT TESTED** (빌드 성공 주장 없음) |

→ **소스·공통 규격·문서·비교 스캐폴드는 구현 완료.**  
→ **실기기 Depth 검증은 Gate NOT TESTED / PARTIAL.**

## 문서

- [ENV_SURVEY.md](docs/ENV_SURVEY.md)
- [ARCHITECTURE.md](docs/ARCHITECTURE.md)
- [DEVICE_COMPATIBILITY.md](docs/DEVICE_COMPATIBILITY.md)
- [TEST_PROTOCOL.md](docs/TEST_PROTOCOL.md)
- [RESULT_COMPARISON.md](docs/RESULT_COMPARISON.md)
- [PHASE2_REPORT.md](docs/PHASE2_REPORT.md)

## 다음 실행 (환경 준비 후)

### Android
1. Android Studio + JDK 17 + SDK 설치
2. `android/` Open → 실기기 Run
3. Depth 지원 기기에서만 Depth Mode 활성화됨

### iOS
1. **macOS + Xcode**에서 `ios/OnNodeDepthPoC.xcodeproj` Open
2. Signing 후 LiDAR(권장) 실기기 Run
3. Windows만으로는 iOS 빌드 불가

## 공통 결과

`shared/measurement_contract.json` → `test-results/{android|ios}/`
