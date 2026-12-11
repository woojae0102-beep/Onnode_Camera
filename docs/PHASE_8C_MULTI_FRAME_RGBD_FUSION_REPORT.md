# PHASE 8-C — Multi-Frame RGB-D Fusion Engine & World Point Cloud Accumulation Report

- **프로젝트:** OnNode Dual Platform Depth PoC (`C:\Users\YHE\Desktop\OnNode_Dual_Platform_Depth_PoC`) `[FACT]`
- **Git 상태:** Branch `main`, HEAD `888c1446e74f2c4602f5616457fd76445dad7c55` (기존 PHASE 7-A ~ 8-B.1 미커밋 변경 전량 보존, reset/checkout/stash 미실행) `[FACT]`
- **이전 기준:** PHASE 8-B.1 (`versionCode = 8`, `versionName = "0.9.3-phase8b1"`, `applicationId = com.onnode.depthpoc`) `[FACT]`
- **현재 기준:** PHASE 8-C (`versionCode = 9`, `versionName = "0.9.4-phase8c"`, `applicationId = com.onnode.depthpoc`) `[FACT]`
- **안전 원칙 준수:** 기존 `MeasurementEngine`, `TimestampGate`, `DepthAcquisition`, `MeasurementContract`, `MeasurementResultWriter`, `MainActivity`, `fusion/`, `corner/`, UI/레이아웃 **전량 무변경**; `DEVICE_UNVERIFIED` 입력은 누적 엔진에서 엄격 거부되며, `GEOMETRY_READY_CANDIDATE`는 최종 READY로 연결되지 않음 (`isProductionReady = false`). `[FACT]`

---

## 1. 기존 코드 분석

PHASE 8-C 착수 전 기존 PHASE 6.x ~ 8-B.1 기하 엔진을 분석한 결과는 다음과 같다. `[FACT]`

1. **좌표계 및 Unprojection (`DepthPointCloudGenerator.kt`):**
   - ARCore 카메라 로컬 좌표계(`+X` right, `+Y` up, `-Z` forward)와 4×4 column-major `Pose.toMatrix()` World 변환 규약이 확립되어 있다. PHASE 8-C는 이 규약을 변경하지 않고 `CameraPose4x4.transformPoint` / `worldToCamera`로 그대로 계승한다. `[FACT]`
2. **기존 `BoxGeometryEstimator.estimateObb`의 다중 시점 3면 클라우드 적용 한계 발견:**
   - 기존 PCA 기반 OBB는 6면 대칭 클라우드에서는 잘 동작하나, 실제 카메라가 박스의 인접한 3면(앞면+측면+상단)만 관측한 비대칭 L/코너형 포인트 클라우드에서는 **원시 PCA 고유벡터가 박스 면 법선이 아닌 3면 대각선 방향으로 회전**하여 `W/L`이 `sqrt(W² + L²)` 방향(예: `300mm → 473mm`)으로 체계적 과대 추정되는 현상을 합성 테스트(`t03`) 중 직접 확인했다. `[FACT]`
   - 해결: `MultiFrameBoxGeometryEstimator`에서 `MultiViewPlaneFusion`이 추출한 **직교 평면 법선 2~3개로 OBB 축을 Gram-Schmidt 정렬**하고, 각 축의 extent는 기존 `BoxGeometryEstimator.robustExtent`를 재사용하도록 설계하여 기존 PHASE 6.x 코드를 수정하지 않고 문제를 해결했다. `[FACT]` `[TEST PASS]`
3. **기존 `PlaneDetector.detectPlanes` 재사용:**
   - 원시 다중 프레임 포인트에 직접 돌리면 카메라가 오래 머문 면으로 밀도가 편향되므로, `VoxelDeduplicator`로 균일 공간 밀도(12mm 보셀)화한 뒤 프레임별/누적 클라우드에 `PlaneDetector`를 재사용한다. `[FACT]`

---

## 2. 신규 아키텍처

기존 `measure/`, `fusion/`, `ui/`와 완전히 분리된 독립 패키지 `com.onnode.depthpoc.multiframe`으로 구현했다. `[FACT]`

```
PerFrameRgbdPacket
    │  (sessionId, frameSequence, timestamps, cameraPose, intrinsics,
    │   resolutions, pointCloud, rgbDetection, depthSampling, mapping/sync,
    │   trackingState, sourceFrameId, inputVerificationState)
    ▼
MultiFrameInputValidator          <-- DEVICE_UNVERIFIED / 세션 / 시퀀스 / Pose / Tracking 차단
    │
    ▼
WorldPointCloudAccumulator        <-- Camera-Local -> World 변환 + maxPoints/maxFrames/TTL
    │
    ▼
BoxInstanceTracker                <-- 5중 동일 물체 검증 (다른 박스 혼합 차단, 기존 누적 보존)
    │
    ▼
VoxelDeduplicator                 <-- 표면 라벨 보존 Voxel Grid + maxVoxels(20,000) + TTL
    │
    ▼
MultiFrameOutlierFilter           <-- SOR + Plane Residual + 단일 프레임 유효 모서리 보존
    │
    ▼
MultiViewPlaneFusion              <-- World 평면 정합 병합 + TOP/FRONT/SIDE 분류
    │
    ▼
MultiFrameBoxGeometryEstimator    <-- 평면-정렬 OBB + 3축 외곽 경계 검증 + CV/Delta 안정성
    │
    ▼
MultiFrameMeasurementCandidate    <-- 독립 후보 결과 (isProductionReady = false, 최종 READY 아님)
```

---

## 3. 신규 파일 및 수정 파일 `[FACT]`

| 파일 | 구분 | 역할 |
|---|---|---|
| `android/app/src/main/java/com/onnode/depthpoc/multiframe/MultiFrameModels.kt` | 신규 | `PerFrameRgbdPacket`, `CameraPose4x4`, `MultiFrameConfig`(`[UNCALIBRATED]`), `AccumulatedWorldPoint`, `FusedPlane`, `DimensionStabilityReport`, `MultiFramePerformanceMetrics`, `MultiFrameMeasurementCandidate` |
| `android/app/src/main/java/com/onnode/depthpoc/multiframe/MultiFrameInputValidator.kt` | 신규 | 10종 입력 검증 실패 상태 구분 및 `DEVICE_UNVERIFIED` 차단 |
| `android/app/src/main/java/com/onnode/depthpoc/multiframe/BoxInstanceTracker.kt` | 신규 | 5중 동일 박스 추적 검증 (World AABB 마진, Pose 연속성, RGB 일관성, 3D→2D 재투영 겹침, Depth 일관성) |
| `android/app/src/main/java/com/onnode/depthpoc/multiframe/WorldPointCloudAccumulator.kt` | 신규 | Session-scoped Camera-Local → World 변환 및 프레임 출처 보존·TTL·상한 관리 |
| `android/app/src/main/java/com/onnode/depthpoc/multiframe/VoxelDeduplicator.kt` | 신규 | 표면 라벨 보존 Voxel Grid 중복 제거 + `maxVoxels`/TTL 퇴출 + 메모리 추정 |
| `android/app/src/main/java/com/onnode/depthpoc/multiframe/MultiFrameOutlierFilter.kt` | 신규 | 공간 해시 기반 SOR + 평면 잔차 필터링 + 단일 프레임 유효 박스 모서리 보존 |
| `android/app/src/main/java/com/onnode/depthpoc/multiframe/MultiViewPlaneFusion.kt` | 신규 | World 평면 법선 정규화 병합 + World `+Y`/직교성 기반 `TOP`/`FRONT`/`SIDE`/`UNKNOWN` 분류 |
| `android/app/src/main/java/com/onnode/depthpoc/multiframe/MultiFrameBoxGeometryEstimator.kt` | 신규 | 직교 평면-정렬 OBB + 3축 양끝 경계 지지 검증 + 다중 프레임 CV/Delta 안정성 추적 |
| `android/app/src/main/java/com/onnode/depthpoc/multiframe/MultiFrameRgbdFusionEngine.kt` | 신규 | 전체 파이프라인 오케스트레이터 + `Tracking LOST`/`Reset` 수명주기 + 유한 큐 `MultiFrameWorker` |
| `android/app/src/test/java/com/onnode/depthpoc/multiframe/MultiFrameRgbdFusionTest.kt` | 신규 | 지침 17의 22개 합성 데이터 단위 테스트 |
| `android/app/build.gradle.kts` | 수정 | `versionCode = 9`, `versionName = "0.9.4-phase8c"` (기존 의존성/플러그인/빌드 구조 무변경) |

> 기존 `MeasurementEngine.kt`, `MainActivity.kt`, `MeasurementContract.kt`, `MeasurementResultWriter.kt`, `fusion/*`, `corner/*`, `activity_main.xml` 등 기존 소스 파일은 **0줄 수정**했다. `[FACT]`

---

## 4. BoxInstanceTracker 구현 (`BoxInstanceTracker.kt`)

정면에서 측면·상단으로 카메라를 이동하면 새로 관측되는 포인트 클라우드의 중심(centroid)이 박스 반폭만큼 이동하므로, 단순 중심점 거리 대신 5가지 검증을 조합했다. 모든 초기 임계값은 `MultiFrameConfig`로 분리했으며 `[UNCALIBRATED]` 상태다. `[FACT]` `[UNCALIBRATED]`

| 검증 축 | 구현 내용 | 초기 실험값 (`[UNCALIBRATED]`) |
|---|---|---|
| A. World Position Consistency | 신규 World 포인트가 기존 추적 3D AABB + 마진 안에 들어오는 비율 | `maxBboxExpandMarginM = 0.22m`, `minWorldProximityRatio = 0.20` |
| B. Camera Pose Continuity | 직전 프레임 대비 카메라 위치 이동량 및 시선 각도 변화량 | `maxPoseJumpM = 0.65m`, `maxPoseAngleJumpDeg = 65°` |
| C. RGB Detection Consistency | 검출 신뢰도 + 정지 시(`dPos < 3cm, dAng < 3°`) 이전 사각형과의 2D IoU 급락 차단 | `minDetectionConfidence = 0.35`, stationary IoU `>= 0.25` |
| D. Reprojection Overlap | 기존 3D 박스 AABB(얇은 단일면은 3D 반마진 보정)를 현재 카메라에 투영한 2D bbox와 현재 RGB 사각형의 IoU | `minReprojectionOverlap = 0.15` |
| E. Depth Consistency | 신규 포인트 중앙 카메라 거리 vs 기존 3D 박스 중심의 현재 카메라 예상 거리 차이 | `maxDepthConsistencyDiffM = 0.45m` |

- 추적 실패 시 현재 프레임은 `CandidateStatus.ASSOCIATION_FAILED`로 거부되며, 기존 누적 Point Cloud와 추적 3D AABB는 **전혀 변조되지 않고 보존**된다 (`t04` 검증). `[TEST PASS]`

---

## 5. World Coordinate Transformation

- `CameraPose4x4`는 column-major 4×4 행렬의 유한성, 하단 행 `[0,0,0,1]`, 상단 3×3 직교성(`R^T R = I`), `det(R) ≈ +1`을 `isValid()`로 검증한다. `[FACT]`
- `transformPoint` (`p_world = R * p_cam + t`) 및 `worldToCamera` (`p_cam = R^T * (p_world - t)`)는 기존 PHASE 6.x ARCore 좌표 규약(`+X` right, `+Y` up, `-Z` forward)을 그대로 유지한다. `[FACT]`
- 회전(`t06`), 평행이동(`t07`), 다중 시점 동일 물리점 재구성 오차 `< 1e-4m`(`t08`)을 단위 테스트로 확인했다. `[TEST PASS]`

---

## 6. Point Cloud Accumulation (`WorldPointCloudAccumulator.kt`)

- 동일 `sessionId` 내에서만 누적하며, 각 포인트마다 `sourceFrameSequence`, `sourceTimestampNs`, `sourceSessionId`, `worldPosition`, `observationCount`, `surfaceLabel`, `confidence`를 보존한다. `[FACT]`
- 프레임당 포인트 상한(`maxPointsPerFrame = 2,500`, 균등 stride 다운샘플링), 최대 프레임 수(`maxFrames = 40`), TTL(`frameTtlNs = 15s`)을 강제한다. `[FACT]` `[UNCALIBRATED]`

---

## 7. Voxel Deduplication & Outlier Filtering

- **`VoxelDeduplicator.kt`:** 설정 가능한 `voxelSizeM = 0.012m` (10~15mm 범위, `[UNCALIBRATED]`) 보셀 키 `(ix, iy, iz, surfaceBucket)`으로 동일 표면의 중복 포인트를 running centroid로 병합하되, `FRONT`/`TOP`/`SIDE` 등 서로 다른 확정 표면은 같은 모서리 보셀에서 잘못 합쳐지지 않도록 분리 관리한다. `maxVoxels = 20,000` 초과 시 가장 오래되고 hit count가 낮은 보셀부터 퇴출한다. `[FACT]` `[TEST PASS]`
- **`MultiFrameOutlierFilter.kt`:** 공간 해시 기반 k-NN SOR(median + MAD 로버스트 임계값)과 병합 평면 잔차(`maxPlaneResidualM = 0.045m`, `[UNCALIBRATED]`) 필터링을 수행한다. **핵심 안전 장치:** `sourceFrameCount == 1`인 보셀이라도 인접 보셀과 `edgePreserveRadiusM = 0.035m` 이내로 연결되어 있거나 유효 평면 위에 있으면 **유효 박스 모서리로 보존**(`preservedSingleFrameEdgeCount` 기록)하고, 공간적으로 고립된 부유 노이즈만 제거한다 (`t10`, `t11` 검증). `[TEST PASS]`

---

## 8. MultiViewPlaneFusion (`MultiViewPlaneFusion.kt`)

- 프레임별 World 포인트와 누적 Voxel 클라우드에서 기존 `PlaneDetector`로 평면을 검출하고, 법선 부호를 canonicalize한 뒤 `|dot(n1, n2)| >= 0.94` 및 `|d1 - d2| <= 0.04m` (`[UNCALIBRATED]`) 조건 충족 시에만 가중 평균으로 병합한다. `[FACT]` `[TEST PASS]`
- 표면 라벨은 카메라 방향만으로 단정하지 않고 World `+Y` 정렬(`|ny| >= 0.70` → `TOP`) 및 수직 주면(`FRONT`)과의 직교성(`|dot| <= 0.35` → `SIDE`)으로 분류한다. `[FACT]` `[TEST PASS]`

---

## 9. Geometry Estimation (`MultiFrameBoxGeometryEstimator.kt`)

- 직교 병합 평면 2~3개가 확보되면 평면 법선 기반 Gram-Schmidt 직교 축으로 OBB를 구성(3면 L자형 PCA 대각선 왜곡 방지)하고 기존 `BoxGeometryEstimator.robustExtent` + `BoxDimensionCalculator.fromObb` + `MeasurementConfidenceEvaluator.evaluate`를 재사용한다. `[FACT]`
- **3축 외곽 경계 검증 (`checkThreeAxisBoundaryCoverage`):** OBB 3축 각각의 최소/최대 끝 15% 구간에 최소 `minBoundarySupportPerEnd = 4` (`[UNCALIBRATED]`)개의 관측 보셀이 존재하고 각 축 extent가 `>= 30mm`일 때만 기하가 완성된 것으로 간주한다. 가려진 외곽 치수를 임의로 보간하거나 추측하지 않고 `GEOMETRY_INCOMPLETE`로 반환한다 (`t13` 검증). `[TEST PASS]`

---

## 10. Dimension Stability

- `widthEstimateHistoryMm`, `lengthEstimateHistoryMm`, `heightEstimateHistoryMm`, 최근 윈도우 최대 변동계수 `dimensionCoefficientOfVariation`, 직전 프레임 대비 최대 변화량 `dimensionDeltaPerFrameMm`을 추적한다. `[FACT]`
- 프레임 수(`minStableFrames = 3`)만 충족했다고 완료 처리하지 않고, `CV <= 0.10` 및 `delta <= 35mm` (`[UNCALIBRATED]`)를 모두 통과해야만 `GEOMETRY_READY_CANDIDATE`를 반환한다 (`t14` 검증). `[TEST PASS]`

---

## 11. Tracking LOST / Reset / Session Lifecycle

- **Tracking LOST:** `onTrackingLost()` 또는 패킷의 `trackingState != "TRACKING"` 감지 즉시 누적된 Tracker, Accumulator, VoxelDeduplicator, PlaneFusion, Stability History를 전면 폐기하고 `CandidateStatus.TRACKING_LOST`를 반환한다. 명시적 `startNewSession` / `reset` 전까지 후속 프레임 누적을 재개하지 않는다 (`t15`). `[TEST PASS]`
- **Reset / Session 변경:** 모든 내부 컴포넌트와 Pending Worker Queue를 초기화하고 `generation` 카운터를 증가시켜 이전 Session 패킷 및 늦게 완료되는 Stale Worker 콜백을 100% 차단한다 (`t16`, `t17`, `t18`). `[TEST PASS]`

---

## 12. Memory 및 Performance

- **상한 적용:** `maxVoxels = 20,000`, `maxPointsPerFrame = 2,500`, `maxFrames = 40`, `frameTtlNs = 15s`, `maxWorkerQueueSize = 4` (`ArrayBlockingQueue`, 초과 시 카메라 블로킹 없이 즉시 drop + `droppedQueueCount++`) (`t19`, `t20`). `[TEST PASS]`
- **성능/메모리 측정:** `MultiFramePerformanceMetrics`에 `accumulationProcessingTimeMs`, `planeFusionProcessingTimeMs`, `geometryEstimationTimeMs`, `totalProcessingTimeMs`, `currentVoxelCount`, `droppedFrameCount`, `rejectedFrameCount`, `staleFrameCount`, `estimatedMemoryUsageBytes`를 프레임마다 기록한다. `[FACT]`

---

## 13. 합성 데이터 테스트 결과 (`MultiFrameRgbdFusionTest.kt`)

> **주의:** 아래 22개 테스트는 모두 **`SYNTHETIC_VERIFIED` 합성 데이터**로 실행된 단위 테스트이며, 실기기 측정 정확도 검증이 아니다. `[FACT]`

| # | 테스트 메서드 | 검증 내용 | 결과 |
|---:|---|---|---|
| 1 | `t01_sameBox_frontToSideCameraMove` | 정면 → 측면 카메라 이동 누적 (`FRONT`+`SIDE`) | `[TEST PASS]` |
| 2 | `t02_sameBox_frontToTopCameraMove` | 정면 → 상단 카메라 이동 누적 (`FRONT`+`TOP`) | `[TEST PASS]` |
| 3 | `t03_sameBox_threeSurfaceAccumulation_readyCandidate` | 3면 누적 → `GEOMETRY_READY_CANDIDATE` (`isProductionReady=false`) | `[TEST PASS]` |
| 4 | `t04_differentBox_rejectedAndExistingCloudPreserved` | 다른 박스 혼합 차단 + 기존 누적 보존 | `[TEST PASS]` |
| 5 | `t05_sameBox_observedCentroidShiftAllowed` | 동일 박스 정면→측면 관측 중심 이동(25cm) 정상 추적 | `[TEST PASS]` |
| 6 | `t06_cameraPose_rotationTransformAccuracy` | Camera Pose 회전 변환 및 왕복 역변환 검증 | `[TEST PASS]` |
| 7 | `t07_cameraPose_translationTransformAccuracy` | Camera Pose 평행이동 변환 검증 | `[TEST PASS]` |
| 8 | `t08_worldCoordinate_multiViewpointConsistency` | 다중 시점 동일 3D 물리점 World 일관성 (`< 0.1mm`) | `[TEST PASS]` |
| 9 | `t09_voxelDeduplicator_mergesRedundantObservations` | 동일 표면 20점 → 1보셀 병합 + 타 표면 분리 | `[TEST PASS]` |
| 10 | `t10_outlierFilter_preservesSingleFrameValidBoxEdge` | 1프레임 유효 박스 모서리 삭제 방지 보존 확인 | `[TEST PASS]` |
| 11 | `t11_outlierFilter_removesIsolatedFloatingNoise` | 고립 부유 노이즈 2건 SOR 제거 확인 | `[TEST PASS]` |
| 12 | `t12_planeFusion_mergesMatchingPlanesAndClassifiesTopFrontSide` | 동일 평면 병합 + `TOP`/`FRONT`/`SIDE` 라벨 분류 | `[TEST PASS]` |
| 13 | `t13_geometry_rejectsIncompleteThreeAxisBoundary` | 단일 평면 / 불완전 3축 → `GEOMETRY_INCOMPLETE` | `[TEST PASS]` |
| 14 | `t14_dimensionStability_tracksCvDeltaAndRejectsUnstable` | 급격한 치수 변동 → `stable=false`, `GEOMETRY_INCOMPLETE` | `[TEST PASS]` |
| 15 | `t15_trackingLost_invalidatesAccumulatedCloud` | Tracking LOST 즉시 폐기 및 재개 차단 | `[TEST PASS]` |
| 16 | `t16_reset_clearsAllComponentsAndRejectsOldSession` | Reset 초기화 및 이전 세션 차단 | `[TEST PASS]` |
| 17 | `t17_sessionChange_blocksOldSessionPackets` | Session ID 불일치 차단 | `[TEST PASS]` |
| 18 | `t18_staleWorker_discardsPreResetInFlightResults` | Reset 전 제출 Stale Worker 콜백 0회 차단 | `[TEST PASS]` |
| 19 | `t19_memoryCaps_enforcesMaxVoxelsMaxFramesMaxPointsPerFrame` | `maxPointsPerFrame`, `maxFrames`, `maxVoxels` 상한 강제 | `[TEST PASS]` |
| 20 | `t20_workerQueueCap_dropsOverflowWithoutBlocking` | Worker Queue 초과 즉시 drop (`droppedQueueCount=2`) | `[TEST PASS]` |
| 21 | `t21_deviceUnverifiedInput_strictlyRejected` | `DEVICE_UNVERIFIED` 입력 엄격 거부 (`COORDINATE_UNVERIFIED`) | `[TEST PASS]` |
| 22 | `t22_syntheticVerifiedInput_acceptedAndTaggedNotProductionReady` | `SYNTHETIC_VERIFIED` 처리 + `isProductionReady=false` | `[TEST PASS]` |

---

## 14. 전체 Regression Test 결과

실행 명령: `./gradlew.bat :app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest --no-daemon` (JDK 17) `[FACT]`

| 테스트 스위트 | 테스트 수 | 실패 | 시간 | 태그 |
|---|---:|---:|---:|---|
| `com.onnode.depthpoc.multiframe.MultiFrameRgbdFusionTest` (PHASE 8-C 신규, 합성) | 22 | 0 | 2.301s | `[TEST PASS]` |
| `com.onnode.depthpoc.fusion.RgbdHardeningAuditTest` (PHASE 8-B.1 회귀) | 18 | 0 | 0.970s | `[TEST PASS]` |
| `com.onnode.depthpoc.fusion.RgbdGeometryFusionTest` (PHASE 8-B 회귀) | 14 | 0 | 0.705s | `[TEST PASS]` |
| `com.onnode.depthpoc.corner.RgbBoxCornerDetectionTest` (PHASE 8-A/8-A.1 회귀) | 12 | 0 | 1.428s | `[TEST PASS]` |
| `com.onnode.depthpoc.measure.FrameProvenanceIntegrityTest` (PHASE 7-A.2 회귀) | 10 | 0 | 0.312s | `[TEST PASS]` |
| `com.onnode.depthpoc.measure.MeasurementMathTest` (PHASE 6.x 회귀) | 9 | 0 | 0.072s | `[TEST PASS]` |
| `com.onnode.depthpoc.measure.MeasurementReliabilityTest` (PHASE 6.x/7-A.1 회귀) | 32 | 0 | 4.226s | `[TEST PASS]` |
| `com.onnode.depthpoc.ui.UserMeasurementUiTest` (PHASE 7-B 회귀) | 12 | 0 | 0.145s | `[TEST PASS]` |
| **합계** | **129** | **0** | — | **`[TEST PASS]`** |
| `OpenCvNativeRuntimeTest` (`androidTest`) | 1+ | — | — | `[DEVICE REQUIRED]` (컴파일만 완료) |

---

## 15. APK Build 결과 `[FACT]`

기존 PHASE 8-B 및 PHASE 8-B.1 APK를 덮어쓰지 않고 보존했으며, PHASE 8-C APK를 별도 파일명으로 보관했다.

| APK 파일 | 크기 (bytes) | SHA-256 | 비고 |
|---|---:|---|---|
| `apk-output/OnNodeDepthPoC-PHASE8C-arm64-debug.apk` | `29,303,321` | `9729DE17870453EDA37463084691EBD524D6E86DFBE058A810BB1EE0B2734E36` | PHASE 8-C 신규 (`versionCode=9`, `0.9.4-phase8c`) |
| `apk-output/OnNodeDepthPoC-PHASE8C-universal-debug.apk` | `143,319,645` | `F30FBF6660939BC12176885F81C49C9E210FEA130FACCAE25D28B0B794645112` | PHASE 8-C 신규 Universal |
| `android/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk` | `361,341` | `17706A3935FE325964631A7B99948B739AC12A1E5B846FFC9894FDB0DACFFAF8` | Instrumentation 테스트 APK |
| `apk-output/OnNodeDepthPoC-PHASE8B1-arm64-debug.apk` | `29,136,459` | `DB006995B780D61E2166543A49DECE2C151452904600422611F4C5BC2DE53845` | 기존 PHASE 8-B.1 원본 보존 |
| `apk-output/OnNodeDepthPoC-PHASE8B1-universal-debug.apk` | `143,152,783` | `F59FFFB65A7E07AE02F6C1C7F4634518F5A823B6B95B2D50BCA86D97A120888E` | 기존 PHASE 8-B.1 원본 보존 |
| `apk-output/OnNodeDepthPoC-PHASE8B-arm64-debug.apk` | `29,120,071` | `65046BBA2C3D6469D5890D9DEC35551FA92FD8D83E4D7BC86C6A69E991389026` | 기존 PHASE 8-B 원본 보존 |
| `apk-output/OnNodeDepthPoC-PHASE8B-universal-debug.apk` | `143,136,395` | `EC19E46F22DCA8AD63303B7D1A4AE976CA95CB66C6482BCC6E0E4611A99D1738` | 기존 PHASE 8-B 원본 보존 |

---

## 16. 실기기 검증이 필요한 항목 `[DEVICE REQUIRED]`

1. **RGB-Depth 좌표 정합 실측 (`DEVICE_UNVERIFIED` → `DEVICE_VERIFIED` 전환 조건):** Galaxy 실기기에서 ARCore `transformCoordinates2d` vs Pinhole Intrinsics `mapping_difference_pixels`, Y축 방향, crop 오프셋 실측.
2. **ARCore Pose 드리프트 및 다중 시점 정합성:** 박스 주위를 90°~180° 이동할 때 World 좌표 누적 오차(이중 벽/ghosting 발생 여부) 및 `BoxInstanceTracker` 5개 `[UNCALIBRATED]` 임계값 캘리브레이션.
3. **실물 노이즈 환경에서의 Voxel/SOR/Plane Fusion 튜닝:** `voxelSizeM`, `sorStdMultiplier`, `maxPlaneResidualM`, `planeMergeMinNormalCos`, `planeMergeMaxOffsetDiffM` 실측 데이터 기반 조정.
4. **실기기 성능 및 발열·메모리 프로파일링:** Galaxy ARM64에서 `MultiFrameWorker` 지연 시간(`totalProcessingTimeMs`)과 프레임 드롭률 측정.
5. **실물 박스 줄자 실측 대비 오차(mm / %) 벤치마크:** 소/중/대 박스 및 반사/무늬/저조도 조건 검증.

---

## 17. 실제 치수 계산 연결 가능 여부

- **현재 판정: 연결 불가 (`NOT READY FOR PRODUCTION INTEGRATION`)** `[FACT]` `[DEVICE REQUIRED]`
- **이유:**
  1. Galaxy 실기기 RGB-Depth 좌표 정합이 여전히 `DEVICE_UNVERIFIED` 상태이다.
  2. `MultiFrameConfig`의 모든 추적/보셀/이상치/평면 병합/안정성 임계값이 `[UNCALIBRATED]` 초기 실험값이다.
  3. 본 PHASE 8-C의 모든 통과 테스트(22/22)는 `SYNTHETIC_VERIFIED` 합성 데이터 기반이며, 실기기 ARCore Depth 노이즈·Pose 드리프트·RGB 오검출 환경에서의 정확도가 검증되지 않았다.
- 따라서 지침에 따라 기존 `MeasurementEngine` 및 최종 치수 저장 경로에는 연결하지 않았다. `[FACT]`

---

## 18. 다음 단계 권고 `[DESIGN DECISION]`

1. **1순위 — Galaxy 실기기 연결 및 PHASE 8-A.2 / 8-B.1 / 8-C 실기기 검증 세션 수행 `[DEVICE REQUIRED]`:**
   - `OnNodeDepthPoC-PHASE8C-arm64-debug.apk` 설치 및 `OpenCvNativeRuntimeTest` 실행
   - 실기기 RGB-Depth 좌표 정합 오차(`mapping_difference_pixels`)와 timestamp skew 로그 수집
   - 실제 다중 시점 박스 스캔 데이터를 녹화(JSON/Binary dump)하여 오프라인 리플레이 테스트셋 구축
2. **2순위 — 실기기 녹화 데이터 기반 `[UNCALIBRATED]` 임계값 캘리브레이션 및 `DEVICE_VERIFIED` 승격 조건 수립 `[DESIGN DECISION]`**
3. **3순위 — 실기기 정확도 기준 통과 후에만 기존 `MeasurementEngine`과의 Shadow 비교 모드 → 최종 통합 검토 `[DESIGN DECISION]`**
