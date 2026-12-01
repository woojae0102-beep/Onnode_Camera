# PHASE 6.1–6.4 — Measurement Engine Reliability Upgrade Report

**대상:** `C:\Users\YHE\Desktop\OnNode_Dual_Platform_Depth_PoC`  
**Android:** `android/`  
**작성 기준일:** 2026-11-30  
**알고리즘 버전:** `phase6.4-reliability-v1`  
**근거 구분:** `[FACT]` 소스/테스트/빌드에서 확인 · `[DEVICE]` Galaxy 등 실기기 미검증

---

## 1. 전체 수정 요약

PHASE 6 감사(CRITICAL/HIGH)에 대응해 측정 엔진을 **기존 Kotlin + ARCore Depth 구조 유지**한 채로 개선했다.

핵심 변화:

1. **카메라 좌표계**: ARCore 규약(+X 오른쪽, +Y 위, −Z 전방)으로 unproject (`Z = -depth`).
2. **Intrinsics**: `textureIntrinsics` → Depth WxH 스케일 + aspect mismatch 거부.
3. **Timestamp gate**: Depth/Frame skew 초과 시 누적 거부.
4. **Safety gate**: `MEASUREMENT_READY`에서만 `width/length/height/cbm` 및 `lwh_computed=true`.
5. **Segmentation**: `centralCropFraction` 실사용, 이중 클러스터 → `TARGET_AMBIGUOUS`, spatial hash 클러스터링.
6. **Surface coverage**: 최소 plane 수 + 직교성 Hard Gate; submodule은 `CANDIDATE_ONLY`만 반환.
7. **OBB extent**: 고정 5–95% 제거 → IQR fence 후 min/max.
8. **Height**: world +Y 정렬 실패 시 `HEIGHT_AXIS_UNRESOLVED`, 임의 최장축 배정 제거.
9. **Multi-frame**: voxel 중복 제거, centroid drift 시 세션 리셋, accepted/rejected/discard 분리.

디자인/레이아웃 변경 없음. OnNode Logistics OS / PWA / FastAPI / iOS 미수정.

---

## 2. 수정 파일 목록

| 파일 | 내용 |
|---|---|
| `measure/MeasurementConfig.kt` | skew/aspect/crop/MAD·IQR/gates/`ALGORITHM_VERSION` |
| `measure/MeasurementStatus.kt` | 신규 상태값 추가 |
| `measure/Point3f.kt` | `u`,`v` 픽셀 메타 |
| `measure/DepthPointCloudGenerator.kt` | −Z unproject, axis validation, aspect gate |
| `measure/TimestampGate.kt` | **신규** Depth/Frame skew |
| `measure/DepthFilter.kt` | (기존 유지) |
| `ar/DepthFrameStats.kt` | `frameTimestampNs` |
| `ar/DepthAcquisition.kt` | frame/depth timestamp 기록 |
| `measure/BoxTargetSegmenter.kt` | central crop, ambiguous, spatial hash |
| `measure/PlaneDetector.kt` | READY 제거 → `CANDIDATE_ONLY` |
| `measure/BoxGeometryEstimator.kt` | IQR robust extent, `assumedCuboid` 조건부 |
| `measure/BoxDimensionCalculator.kt` | height unresolved → 확정치수 금지 |
| `measure/MultiFrameAccumulator.kt` | voxel dedup, drift reset, 카운터 |
| `measure/MeasurementEngine.kt` | hard gates, READY-only dims, timestamp ingest |
| `measure/MeasurementConfidenceEvaluator.kt` | (기존 가중치 유지) |
| `ui/MainActivity.kt` | timestamp 인자 전달 (UI 문구 최소) |
| `data/MeasurementContract.kt` | candidate_*/failure_reason/timestamp_mismatch_count |
| `data/MeasurementResultWriter.kt` | READY-only 최종 치수 |
| `test/.../MeasurementMathTest.kt` | 좌표/OBB/CBM 갱신 |
| `test/.../MeasurementReliabilityTest.kt` | **신규** 게이트·실패·누적 테스트 |

---

## 3. Camera Coordinate 부호 검증 결과

`[FACT]` 단위 테스트 `camera_axis_conventions_center_right_up`, `unproject_arcore_camera_local_z_negative_forward` 통과.

| 검증 | 기대 | 결과 |
|---|---|---|
| 화면 중앙 | ≈ (0,0,−d) | 통과 |
| 화면 오른쪽 | +X | 통과 |
| 화면 위쪽(작은 v) | +Y | 통과 |
| `validateCameraAxisConventions` | true | 통과 |

World Pose 일관성(카메라 회전 시 정적물체)은 **합성 Pose 테스트로 부분 검증 가능하나, ARCore 실기기 Pose 루프는 `[DEVICE]`**.

---

## 4. Intrinsics 적용 방식

`[FACT]` `DepthPointCloudGenerator.scaleIntrinsicsToDepth`:

- 소스: `Camera.getTextureIntrinsics` (Depth↔GPU texture 정렬 가정, ARCore Depth 가이드 관행).
- 스케일: `sx=depthW/iw`, `sy=depthH/ih` 후 fx,fy,cx,cy 적용.
- **aspect mismatch** > `maxIntrinsicsAspectMismatch`(기본 8%) → `COORDINATE_MAPPING_FAILED` (침묵 스케일 거부).
- `imageIntrinsics` 미사용: Depth 픽셀 직접 unproject 경로이므로 CPU 이미지 매핑이 아님.
- `Frame.transformCoordinates2d` **의도적으로 미사용**: Depth 픽셀 + depth-scaled texture intrinsics 경로에서는 필수가 아님. CPU IMAGE_PIXELS↔depth 매핑이 필요할 때만 필요. `[FACT]` 코드 주석 및 구현.

---

## 5. Depth 좌표 매핑 방식

| 단계 | 좌표계 |
|---|---|
| 입력 | Depth image (u→우, v→하), mm |
| Intrinsics | Depth WxH로 스케일된 texture intrinsics |
| Unproject | Camera-local: X=(u−cx)·d/fx, Y=(cy−v)·d/fy, Z=−d |
| World | `Pose.transformPoint` |
| 무효 | depth≤0, aspect fail, axis validation fail → 클라우드 미포함 |

Crop/회전: aspect gate로 큰 framing 불일치는 거부. Display/View 좌표는 이 경로에 사용하지 않음.

---

## 6. Timestamp 동기화 처리

`[FACT]` `TimestampGate` + `MeasurementEngine.ingest`:

1. `|frameTs − depthTs| > maxDepthPoseSkewNs` (기본 50ms) → `DEPTH_TIMESTAMP_MISMATCH`, 누적 제외.
2. depth 또는 frame ts가 0이면 플랫폼 생략으로 간주해 통과(불일치를 증명할 수 없음).
3. `timestampMismatchCount`를 outcome/JSON에 기록.
4. 과거 Pose 버퍼는 **미구현** — 불일치 시 해당 프레임 거부(현재 Pose로 강제 변환하지 않음).

50ms는 설정값이며 기기별 실측 튜닝은 `[DEVICE]`.

---

## 7. Point Cloud 개선 사항

- −Z 전방 unproject + axis self-check per frame.
- Aspect mismatch 거부.
- Timestamp mismatch 프레임 제외.
- Multi-frame voxel dedup (`voxelSizeM` 기본 15mm).
- 프레임당/누적 상한 유지 (`maxPointsPerFrame`, `maxAccumulatedPoints`).

---

## 8. Segmentation 개선 사항

`[FACT]` `BoxTargetSegmenter`:

- `centralCropFraction`을 depth `(u,v)` 기준으로 실제 적용.
- World-origin radial 밴드 제거; crop 후 centroid 주변 거리 밴드.
- 2개 이상 유력 클러스터(크기비 ≥0.45) → `TARGET_AMBIGUOUS` (최대 클러스터 강제 확정 금지).
- Spatial hash 이웃 탐색(대규모 O(n²) 완화).
- 내부 성공 상태 = `CANDIDATE_ONLY` (최종 READY 아님).

---

## 9. Plane 및 OBB 개선 사항

- PlaneDetector 성공 시 `CANDIDATE_ONLY`만 반환.
- READY Hard Gate: `minPlanesForReady`(기본 2) + `minOrthoScoreForReady`(기본 0.35).
- OBB: PCA 축 + **IQR fence 후 min/max** (5–95% 축소 문제 완화).
- `assumedCuboid=true`는 shapeValidated(평면·직교 Hard Gate 통과)일 때만.

---

## 10. Surface Coverage 판정 기준

초기 버전 근거(문서화):

- 단일 평면만으로는 3축 치수를 관측 근거로 확정할 수 없음.
- 서로 다른 법선(직교성 점수)이 있는 **≥2 plane**을 최소 기하 근거로 요구.
- 3면 하드코딩은 하지 않음; 직교 2면 + height 축 해결로 치수 후보 가능하나, confidence/안정성 게이트가 추가.

미달 시 `INSUFFICIENT_SURFACE_COVERAGE`. 관측 plane 수/직교 점수는 outcome note·planeSummaries에 기록.

---

## 11. Height 판정 방식

- OBB 축 중 world +Y(|ny|) 정렬 ≥0.65 → Height.
- 미달 → `HEIGHT_AXIS_UNRESOLVED`, 최종 치수 null.
- “가장 긴 변 = Height” 임의 배정 **제거**.
- 기울어진 박스의 바닥면 기반 Height는 **미완성** `[DEVICE]`/후속.

---

## 12. Multi-frame 개선 사항

`[FACT]` `MultiFrameAccumulator`:

| 기능 | 상태 |
|---|---|
| 동일 세션 누적 | O |
| Timestamp 검증 후만 수용 | Engine ingest에서 O |
| Tracking 확인 | Engine ingest에서 O |
| Voxel 중복 제거 | O |
| Centroid drift → 오염 리셋 | O (`maxSessionCentroidDriftM`) |
| acceptedFrames = 현재 deque 크기 | O |
| rejected / discardedOld / contaminationResets | O |
| 박스 이동·신물체 ML 인식 | 없음 — drift proxy만 |

---

## 13. Confidence 및 Hard Gate

Confidence는 **품질 점수**이며 READY의 필요조건 중 하나일 뿐.

Hard Gates (모두 통과해야 READY):

1. 최소 누적 프레임  
2. 최소 포인트  
3. Segmentation 성공(비모호)  
4. Surface coverage (planes + ortho)  
5. OBB 성공  
6. Height resolved  
7. Dimension CV 안정성  
8. `minConfidenceForReady`

실패 시 dimensions 항상 null.

---

## 14. JSON 최종 결과 규칙

`[FACT]` `MeasurementResultWriter`:

`MEASUREMENT_READY` **이고** dimensions non-null일 때만:

- `width_mm`, `length_mm`, `height_mm`, `cbm` 설정  
- `lwh_computed=true`

그 외:

- 위 필드 null, `lwh_computed=false`  
- 진단: `candidate_*`, `failure_reason`, `timestamp_mismatch_count`, confidence, plane 등 가능  
- 기존 필드 의미 유지; candidate는 확정치수 아님을 필드명으로 구분

---

## 15. 합성 테스트 결과

`./gradlew :app:testDebugUnitTest --tests com.onnode.depthpoc.measure.*`

| 스위트 | 결과 |
|---|---|
| `MeasurementMathTest` | **9/9 PASS** |
| `MeasurementReliabilityTest` | **15/15 PASS** |
| **합계** | **24/24 PASS** |

포함:

- Noise-free 6면 박스 400×300×250mm / CBM 0.03 (허용 ≈±25–30mm)  
- Yaw 0/30/45/90° extent 복원  
- Noise ±2mm → 허용 ≈±50mm  
- Pitch 15° extent  
- Axis sign / CBM / plane / empty engine

---

## 16. 실패 테스트 결과

다음에서 **최종 dims null** 확인 `[FACT]`:

| 조건 | 상태/결과 |
|---|---|
| 프레임 부족 | dims null |
| 빈 클라우드 | dims null |
| 이중 박스 모호 | `TARGET_AMBIGUOUS`, 박스 포인트 empty |
| 단일 평면 시트 | READY 아님 / dims null |
| Timestamp skew | Gate reject |
| Plane submodule | `MEASUREMENT_READY` 반환 안 함 |

일부 실패 시나리오(Tracking 손실 중 ingest, Intrinsics null 실기기)는 단위 테스트가 아닌 `[DEVICE]`.

---

## 17. Regression 테스트 결과

| 항목 | 결과 |
|---|---|
| 단위 테스트 24건 | PASS |
| `assembleDebug` | **BUILD SUCCESSFUL** |
| 레이아웃/디자인 | 미변경 `[FACT]` |
| Depth close() | `DepthAcquisition` finally 유지 |
| Save 버튼 / JSON 스키마 확장 | 호환 필드 + optional candidate |
| ARCore Session / Permission / Heatmap | 코드 경로 유지 (실행은 `[DEVICE]`) |

---

## 18. 빌드 결과

- **Gradle:** `:app:testDebugUnitTest` + `:app:assembleDebug` → SUCCESS  
- **APK:** `android/app/build/outputs/apk/debug/app-debug.apk`  
- **복사본:** `apk-output/OnNodeDepthPoC-debug.apk`  
- **크기:** 7,370,548 bytes  
- **SHA-256:** `61E833BD9F8DB3995E2192B6401E440DF8DBF704475D5411A9012814DDEB96F7`

---

## 19. 성능 및 메모리 관련 결과

| 항목 | 상태 |
|---|---|
| Spatial hash 클러스터링 | 구현 `[FACT]` |
| Voxel dedup / max points | 구현 `[FACT]` |
| Save 측정 | `saveExecutor` 백그라운드 `[FACT]` |
| ingest on GL/frame 콜백 | 여전히 프레임 경로에서 실행 — 부하 실측은 `[DEVICE]` |
| 25k점 O(n²) 벤치 수치 | **미측정** (상한을 20k로 유지, hash로 완화) |

---

## 20. 아직 남은 문제

1. Depth↔Texture **crop/letterbox**가 aspect 한도를 넘는 기기에서의 정밀 매핑(필요 시 `transformCoordinates2d` 재검토) — `[DEVICE]`  
2. Depth timestamp에 대응하는 **과거 Pose 버퍼** 미구현 (현재는 프레임 거부만)  
3. 바닥 Plane 기반 기울어진 박스 Height  
4. 박스 이동/신물체: centroid drift proxy만, 명시적 대상 ID 없음  
5. ingest 중 unproject 비용의 실기기 프레임레이트 영향  
6. 부분 관측(2–3면) 시 OBB 치수 편향 — Hard Gate로 완화했으나 완전 해결 아님  
7. Galaxy Depth 품질·실제 화물 mm 오차 — **미검증**

---

## 21. 실제 Galaxy 기기에서 검증할 항목

1. Depth/Frame timestamp skew 분포 → `maxDepthPoseSkewNs` 튜닝  
2. texture vs depth aspect / crop 여부  
3. 정지 단일 박스 400×300×250mm급 실측 vs READY 치수  
4. 배경 대형물·이중 박스 → `TARGET_AMBIGUOUS` / 미확정  
5. 한 면만 보이는 경우 → READY 금지  
6. 카메라 크게 움직일 때 drift reset·재누적  
7. Tracking PAUSED/LOST 시 숫자 미노출  
8. JSON: 비READY에서 `lwh_computed=false` 및 치수 null  
9. Heatmap/권한/세션 회귀  
10. 연속 사용 시 메모리·프레임 드롭

---

## 최종 판정

**B. 조건부 완료 — 일부 문제 추가 수정 필요**

이유:

- 감사 CRITICAL(좌표 부호, READY 밖 치수 노출, 최대클러스터 강제, timestamp 미검증)은 코드/단위테스트로 **수정·검증됨** `[FACT]`.  
- 그러나 **실기기 Depth 정합·실측 mm 정확도·Pose 히스토리·ingest 성능**은 미검증 `[DEVICE]`.  
- 실화물 READY 확정 품질을 단정할 수 없으므로 A(실기기 검증 진행 가능 수준의 핵심 수정 완료에 가깝지만, 보고서 기준상 남은 구조 이슈로) **조건부 완료(B)** 로 판정한다.

실기기 Galaxy 검증(§21) 통과 후 A로 상향 가능.

---

*이 문서는 합성 단위 테스트와 로컬 debug 빌드에 근거한다. Depth 획득 성공 ≠ 화물 치수 확정을 의미하지 않는다.*
