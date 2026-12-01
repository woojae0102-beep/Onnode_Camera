# PHASE 6 — Markerless Box Measurement Implementation Report

작성일: 2026-11-30  
대상: `OnNode_Dual_Platform_Depth_PoC` (Android)  
디자인 변경: **없음** (기존 레이아웃 유지, 상태 문구만 확장)

---

## 1. 구현 완료 기능

- Depth16 전처리(범위 필터 + 3×3 median)
- Texture intrinsics → Depth 해상도 스케일 후 핀홀 unprojection
- Camera Pose → World point cloud
- Multi-frame 누적 (TRACKING만)
- 중앙/거리 밴드 + 클러스터 기반 box segmentation
- RANSAC plane detection
- PCA OBB + percentile extent
- W/L/H 매핑 (world +Y ≈ Height 규칙) 및 CBM
- Confidence quality score (물리 정확도 ≠)
- JSON 확장 저장 (`lwh_computed` 조건부)
- 기존 «결과 저장» 버튼에 측정 연결
- 합성 데이터 단위 테스트

## 2. 새로 생성한 파일

`android/app/src/main/java/com/onnode/depthpoc/measure/`

- `MeasurementConfig.kt`
- `Point3f.kt` (+ `CameraIntrinsicsMm`, `DepthGrid`)
- `DepthFilter.kt`
- `DepthPointCloudGenerator.kt`
- `BoxTargetSegmenter.kt`
- `PlaneDetector.kt`
- `BoxGeometryEstimator.kt`
- `MultiFrameAccumulator.kt`
- `BoxDimensionCalculator.kt`
- `MeasurementConfidenceEvaluator.kt`
- `MeasurementEngine.kt`
- `MeasurementStatus.kt`

테스트: `android/app/src/test/java/.../MeasurementMathTest.kt`  
문서: `PHASE_6_IMPLEMENTATION_REPORT.md`

## 3. 수정한 기존 파일

- `DepthAcquisition.kt` — `depthMmGrid` 노출
- `ArCoreSessionManager.kt` — empty result에 grid null
- `MainActivity.kt` — ingest + save 시 measure (UI 레이아웃 미변경)
- `MeasurementContract.kt` / `MeasurementResultWriter.kt` — 측정 필드
- `shared/measurement_contract.json` — 스키마 확장 (`lwh_computed` const 해제)
- `app/build.gradle.kts` — versionName `0.2.0-phase6`, JUnit

## 4–12. 알고리즘 요약

| 항목 | 내용 |
|---|---|
| 알고리즘 | Filter → Unproject → World merge → Segment → RANSAC planes → PCA OBB → W/L/H/CBM → Confidence |
| W/L/H | OBB 축 투영 + percentileile; H=world +Y 정렬 축; 나머지 L≥W |
| CBM | `W_m×L_m×H_m` (= mm³/1e9) |
| Intrinsics | **적용** — `Camera.textureIntrinsics`를 depth WxH로 스케일 |
| Point cloud | **적용** — mm→m, Pose.transformPoint |
| Segmentation | **적용** (휴리스틱; ML 없음) |
| Plane / OBB | **적용** (순수 Kotlin, 외부 geom 라이브러리 없음) |
| Multi-frame | **적용** — 백그라운드 누적, UI 신규 화면 없음 |

## 13. Confidence Score 기준

가중 합(정규화): valid depth ratio, point count, segmentation, planes, orthogonality, multi-frame, stability(CV), height-axis.  
**물리 mm 오차율이 아님.** `minConfidenceForReady=0.45` 미만 → `LOW_CONFIDENCE`.

## 14. JSON 예시 (개념)

```json
{
  "lwh_computed": true,
  "measurement_status": "MEASUREMENT_READY",
  "width_mm": 398.2,
  "length_mm": 301.5,
  "height_mm": 248.0,
  "cbm": 0.0298,
  "confidence_score": 0.61,
  "algorithm_version": "phase6-obb-v1",
  "camera_intrinsics": { "fx": ..., "fy": ..., "cx": ..., "cy": ..., "image_width": 160, "image_height": 120 }
}
```
실패 시 `width_mm` 등 null, `lwh_computed=false`.

## 15. 빌드 결과

`gradlew testDebugUnitTest assembleDebug` → **BUILD SUCCESSFUL** (2026-11-30)  
APK: `apk-output\OnNodeDepthPoC-debug.apk` (재복사됨)

## 16. 테스트 결과

`MeasurementMathTest` (합성 Point Cloud): **통과** (Gradle `testDebugUnitTest` 성공)  
실기기 정확도 테스트: **미실시**

## 17. 아직 미구현 / 제한

- RGB 비전 박스 검출 / ML segmentation
- 완전한 3면 관측 강제 UI 가이드
- 서버/PWA 연동
- 물리 캘리브레이션·±mm 보장
- Depth↔CPU `transformCoordinates2d` 픽셀 단위 정밀 매핑(현재 texture-intrinsics 스케일 방식)

## 18. 실기기에서 검증할 것

1. Intrinsics/Depth 스케일이 기기에서 합리적인지  
2. 단일 박스·바닥 위·적절한 조명에서 segmentation  
3. 여러 각도 촬영 시 multi-frame 안정성  
4. JSON의 W/L/H vs 줄자  
5. 박스 없음/가림/유리/흑색에서 `BOX_NOT_DETECTED` 등

## 19. 측정 가능/불가 조건 (현재 구현 수준)

**가능(조건부 추정):** Depth 지원 기기, TRACKING, 충분히 누적된 프레임, 전방 직육면체형 화물, 텍스처/모션으로 Depth 형성.  
**불가/실패 유도:** Depth 미지원, Tracking 손실, 데이터 부족, 바닥만 보이는 경우, 임의 숫자 생성 금지 경로.

**중요:** 합성 테스트 성공 ≠ 스마트폰 실측 정확도 검증.
