# Result Comparison — Android vs iOS

상태 값: PASS / PARTIAL / FAIL / NOT TESTED

| 항목 | Android | iOS |
|---|---|---|
| Device Model | NOT TESTED (ADB 없음) | NOT TESTED (Mac 없음) |
| OS Version | NOT TESTED | NOT TESTED |
| Depth API | ARCore Depth (소스 구현) | ARKit sceneDepth / smoothedSceneDepth (소스 구현) |
| Depth 지원 검사 | 코드: `isDepthModeSupported` | 코드: `supportsFrameSemantics` |
| Depth 획득 성공률 | NOT TESTED | NOT TESTED |
| Depth 해상도 | NOT TESTED | NOT TESTED |
| 유효 Pixel 비율 | NOT TESTED | NOT TESTED |
| Tracking 상태 | NOT TESTED | NOT TESTED |
| 프레임 획득 속도 | NOT TESTED | NOT TESTED |
| 박스 표면 품질 | NOT TESTED | NOT TESTED |
| 거리별 품질 | NOT TESTED | NOT TESTED |
| 발열 및 안정성 | NOT TESTED | NOT TESTED |

## 이미 확인된 플랫폼 차이 (설계 수준)

1. **단위**: Android DEPTH16 = mm, iOS depthMap = m  
2. **Confidence**: 서로 다른 원본 메타 — 동일 점수 변환 금지  
3. **하드웨어**: Android는 Depth API 지원 폰 필요, iOS Scene Depth는 통상 LiDAR  
4. **빌드 호스트**: Android는 Windows 가능, iOS는 macOS+Xcode 필수  

실기기 결과가 쌓이면 `test-results/comparison/` JSON을 갱신한다.
