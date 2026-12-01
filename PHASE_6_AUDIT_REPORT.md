# PHASE 6-AUDIT — Markerless Box Measurement Algorithm Verification

**대상:** `C:\Users\YHE\Desktop\OnNode_Dual_Platform_Depth_PoC`  
**감사일:** 2026-11-30  
**성격:** 코드 읽기 전용 감사. **소스/테스트/의존성 미수정.**  
**근거 구분:** `[FACT]` 코드에서 확인 · `[INFER]` 논리 추론 · `[DEVICE]` 실기기 검증 필요

---

## 1. 전체 감사 요약

PHASE 6는 **측정 파이프라인 골격**(Depth 필터 → unproject → world 누적 → segment → RANSAC/OBB → W/L/H/CBM → confidence → JSON)을 실제로 구현했고, 합성 Point Cloud 단위 테스트 8건은 통과한 상태다.

그러나 코드만으로 볼 때 **미터 단위 치수의 정확성을 담보할 수 없다.**

핵심 사유:

1. Depth↔Texture 좌표를 **단순 해상도 비율 스케일**로만 맞추고, ARCore가 권장하는 `transformCoordinates2d` / crop 처리를 **사용하지 않음** `[FACT]`.
2. Segmentation이 문서/설정의 **central crop을 구현하지 않음**; 최대 클러스터·거리 밴드만 사용 → 오검출 경로 존재 `[FACT]`.
3. **3면 관측을 강제하지 않은 채** OBB extent로 치수를 산출·노출 가능 `[FACT]`.
4. Height 미해결·LOW_CONFIDENCE·INSUFFICIENT_VIEW_COVERAGE 상태에서도 **숫자 치수를 JSON에 넣을 수 있음** `[FACT]`.

**최종 판정: B. 조건부 통과 — 일부 수정 후 PHASE 7 진행**  
(합성 수학 검증은 통과했으나, 실측 가능 구조로 보기엔 HIGH/CRITICAL 이슈가 남아 핵심 수정 후 재검증이 필요.)

---

## 2. Intrinsics 및 좌표계 문제

### 2.1 확인된 사실

| # | 내용 | 근거 |
|---|---|---|
| 1 | Intrinsics 소스는 `frame.camera.textureIntrinsics` | `DepthPointCloudGenerator.generateWorldFromFrame` L104 |
| 2 | Depth 그리드에 `fx,fy,cx,cy`를 `depthW/iw`, `depthH/ih`로 **독립 스케일** | `scaleIntrinsicsToDepth` L36–L41 |
| 3 | Unproject: `X=(u-cx)Z/fx`, `Y=(v-cy)Z/fy`, `Z=depth_m` | `unprojectDepthPixel` L56–L60 |
| 4 | World: `camera.pose.transformPoint` | `cameraToWorld` L63–L66 |
| 5 | 단위: Depth mm → geometry **meters** | `MeasurementConfig.mmToMeters` |
| 6 | `Frame.transformCoordinates2d` **미호출** | 프로젝트 전역 Grep |
| 7 | `imageIntrinsics` **미사용** | Grep |
| 8 | Display rotation / crop 보정 로직 **없음** | Point cloud 경로 |

### 2.2 ARCore 문서와의 정합 (코드 vs 문서)

- ARCore Depth 가이드: Depth는 GPU/texture 계열과 맞추되, CPU 이미지와는 **aspect/crop** 차이가 날 수 있으며 `transformCoordinates2d`로 변환하라고 명시.
- Raw Depth 코드랩: textureIntrinsics를 depth 크기에 맞춰 쓰는 패턴은 있으나, **crop이 있는 경우 단순 비율만으로는 부족**할 수 있음 `[INFER]` + 문서.

### 2.3 판정

| 이슈 | 심각도 | 코드만 판정? |
|---|---|---|
| 단순 sx/sy 스케일이 crop·비등방 관계에서 오차 | **HIGH ~ CRITICAL** | 구조적 위험은 `[FACT]`, 기기별 오차량은 `[DEVICE]` |
| 이미지 row(v) 증가 방향 vs 카메라 Y-up 부호 | **HIGH** | 부호 가정은 `[INFER]`, 실측 `[DEVICE]` |
| Pose 단위(m)와 Depth(m) 일치 | **양호(의도)** | `[FACT]` 문서·변환 일관 |

**영향:** 포인트 클라우드가 체계적으로 스케일/전단 왜곡되면 OBB 치수가 **일관되게 틀어짐**.

**권장:** Depth 픽셀 → texture normalized → (필요 시) image pixels에 `transformCoordinates2d` 적용 후, depth 해상도에 맞는 intrinsics로 unproject. 기기에서 known-size target으로 검증.

---

## 3. Depth → Point Cloud 문제

| 항목 | 상태 |
|---|---|
| stride 해소 후 row-major grid | `[FACT]` `DepthAcquisition`에서 처리 후 `depthMmGrid` 전달 |
| 0 / min/max 필터 | `[FACT]` `DepthFilter` |
| 샘플링 `depthSampleStep=2`, max 4000/frame | `[FACT]` 해상도·밀도 손실 |
| GL 스레드에서 프레임당 cloud 생성 | `[FACT]` `MainActivity.handleFrame` → `ingest` — 지연 가능 `[INFER]` |

**버그성 이슈**

- **PCD-1 (MEDIUM):** 예외를 `generateWorldFromFrame`에서 swallow → `INTRINSICS_UNAVAILABLE`만 설정, 원인 로그 없음.
- **PCD-2 (MEDIUM):** median 필터가 모서리를 뭉갤 수 있음 (의도적 trade-off).

---

## 4. Segmentation 문제

### 4.1 코드 실제 동작 `[FACT]`

`BoxTargetSegmenter.segment`:

1. 포인트 수 검사  
2. **월드 원점 기준 XZ radial** 중앙값 ± `segmentDepthBandM`(0.45m)  
3. `largestCluster` (링크 반경 0.08m, O(n²))  
4. 거의 평면 바닥( ySpan&lt;0.05 & xzSpan&gt;0.6 ) 거부  
5. `centralCropFraction` **읽지 않음** (설정만 존재)

KDoc의 “central crop”은 **구현과 불일치** `[FACT]`.

### 4.2 시나리오 평가

| 시나리오 | 예상 동작 (코드 기준) | 위험 |
|---|---|---|
| 박스 중앙 | radial median≈박스면이면 통과 가능 | 보통 |
| 박스 좌/우 | 이미지 중앙 강제 없음 → 가능하나 배경 큰 클러스터에 패배 | **HIGH** |
| 뒤 배경 | radial band에 배경 유입 가능 | **HIGH** |
| 바닥과 Depth 유사 | 바닥 거부 휴리스틱 약함(ySpan만) | **HIGH** |
| 박스 2개 | **가장 큰 클러스터** 선택 — 잘못된 박스 | **CRITICAL** |
| 부분 가림 | 클러스터 축소 → OBB 축소 | HIGH |
| 불규칙 물체 | 직육면체 검증 거의 없음 → 통과 가능 | **HIGH** |

**SEG-1 CRITICAL:** 다중 객체 시 “가장 큰 연결 성분” = 박스 확정.  
**SEG-2 HIGH:** `centralCropFraction` dead config.  
**SEG-3 MEDIUM:** segment 성공 시 status를 `MEASUREMENT_READY`로 표기 (후보인데 READY) — 엔진이 덮어쓰지만 혼란.

---

## 5. Plane Detection 문제

| 항목 | 값/동작 `[FACT]` |
|---|---|
| RANSAC iters | 80 |
| Inlier 거리 | 0.02 m |
| minPlanePoints | 40 |
| maxPlanes | 3 |
| 법선 | 三点 cross + PCA refine (`powerIterationNormal`) |
| 직교성 | `orthogonalityScore` — confidence에만 사용 |

**PLN-1 HIGH:** `MeasurementEngine`은 plane이 약해도 **OBB로 치수 진행** (L153 주석). 평면 0~1개여도 치수 가능.  
**PLN-2 MEDIUM:** plane 1개만 있어도 `PlaneDetectionResult.status = MEASUREMENT_READY`.  
**PLN-3 MEDIUM:** `estimateArea`는 AABB 프록시 — 부정확.  
**PLN-4 LOW:** RANSAC 시드 고정(42) — 재현엔 유리, 최선 inlier는 아닐 수 있음.

**3면 미관측:** 강제 조건 **없음** → 한두 면 포인트만으로 OBB가 “가득 찬 박스”처럼 길이를 추정 → **치수 과소/왜곡** `[FACT]`+`[INFER]`.

---

## 6. PCA / OBB 문제

| 항목 | 평가 |
|---|---|
| 공분산 | centroid 기준 합산 `[FACT]` (1/(n-1) 정규화 없음 — 축 방향에는 무관) |
| Eigen | power iteration + cross — 근사 `[FACT]` |
| Percentile 5–95% | extents **체계적 축소** `[FACT]` |
| `assumedCuboid=true` 항상 | 검증 없이 가정 `[FACT]` |

**OBB-1 HIGH:** 면 누락 시 해당 축 extent 과소.  
**OBB-2 MEDIUM:** percentile이 실치수보다 작게 만듦 (테스트도 ±40mm 허용).  
**OBB-3 MEDIUM:** 축 순서=고유값 크기 — W/L/H 매핑은 별도 중력 규칙에 의존.

합성 0°/30° 테스트는 통과하나 허용오차가 넓음 (`MeasurementMathTest`) `[FACT]`.

---

## 7. Multi-frame 문제

| # | 확인 | 결과 |
|---|---|---|
| 1 | Tracking 확인 | `ingest`에서 TRACKING만 수용 `[FACT]` |
| 2 | Pose 적용 | 프레임별 `cam.pose.transformPoint` `[FACT]` |
| 3 | World 통합 | 단순 concat `[FACT]` |
| 4 | 중복 제거 | **없음** |
| 5 | 이상치 제거(누적 단계) | **없음** (필터는 프레임 내 Depth만) |
| 6 | 박스 이동 | **미처리** — 궤적 혼합 |
| 7 | 새 물체 유입 | 누적에 섞임 |
| 8 | max points | 25000 |
| 9 | 오래된 프레임 | deque max 45, FIFO drop |
| 10 | 지연 | segment O(n²), 매 프레임 cloud — `[INFER]` jank 가능 |

**MF-1 HIGH:** 정적 장면 가정이라 박스/카메라 외 물체 변화 시 클라우드 오염.  
**MF-2 MEDIUM:** `acceptedFrames`는 드롭되어도 감소하지 않음 (카운터 의미 왜곡).  
**MF-3 MEDIUM:** `ingest`가 프레임만 모여도 UI `MEASUREMENT_READY` 설정 (실제 measure 전) L93–97.

---

## 8. W/L/H 및 CBM 문제

| 규칙 | 코드 |
|---|---|
| H = world +Y와 \|align\|≥0.65 축 | `BoxDimensionCalculator` |
| 미해결 시 가장 큰 extent를 H로 **잠정** 배정 | L48–52 `[FACT]` |
| L≥W | 나머지 둘 정렬 |
| CBM = 곱 | 단위 m 일관 |

**ARCore world Y ≈ up:** 일반적으로 맞음 `[INFER]` (플랫폼 문서); 세션/트래킹 품질은 `[DEVICE]`.

**HGT-1 HIGH:** `heightAxisResolved=false`여도 엔진이 dims를 **노출** (`exposeDims`에 `INSUFFICIENT_VIEW_COVERAGE` 포함) L190–207.  
**HGT-2 MEDIUM:** 기울어진 박스에서 “가장 큰 변 = H” 잠정이 잘못될 수 있음.  
**HGT-3 LOW:** W/L은 화물 관례(가로/세로)와 다를 수 있음 — 문서화는 되어 있음.

CBM은 입력이 틀리면 같이 틀림 — 별도 버그보다 **상류 오차 전파**.

---

## 9. Confidence 문제

| 항목 | 내용 `[FACT]` |
|---|---|
| 정규화 | ratio, points/2000, planes/3, frames/minFrames, CV 등 |
| 가중 합 | 정규화 후 가중합 — 합≈1.0 설계 |
| 노트 | “not mm accuracy” 명시 |
| 임계값 0.45 | `minConfidenceForReady` — **경험적, 근거 문서화 약함** |
| READY 연결 | score&lt;0.45 → LOW_CONFIDENCE **이지만 dims는 여전히 노출** |

**CNF-1 HIGH:** LOW_CONFIDENCE / INSUFFICIENT_VIEW_COVERAGE에서도 치수 숫자 저장 가능.  
**CNF-2 MEDIUM:** planeCount=0이어도 cPlanes=0일 뿐 차단 안 함.  
**CNF-3 MEDIUM:** 0.45 근거 부족.  
**CNF-4 LOW:** valid_depth_ratio와 point_count 일부 상관 — 중복 가점 가능.

문서/코드 notes는 물리 정확도와 **구분**되어 있음 `[FACT]` — 양호.

---

## 10. 테스트 커버리지

기존 `MeasurementMathTest.kt` (8 tests, 이전 실행 시 전부 통과):

| 영역 | 존재? | 평가 |
|---|---|---|
| A. 수학 단위 | 부분 (filter, unproject, cbm) | 양호 |
| B. Depth→Cloud (AR Frame) | **없음** | 필요 |
| C. Segmentation 시나리오 | empty만 | **부족** |
| D. Plane | flat sheet 1건 | 부족 |
| E. OBB/WLH | 0°, 30° (관대한 tol) | 부분 |
| F. Multi-frame | **없음** | 필요 |
| G. Engine 통합 (합성 cloud inject) | empty measure만 | **부족** |
| H. 오류 경로 | empty engine | 부분 |

**추가 권장 테스트 (구현은 후속 PHASE — 본 감사에서는 미작성):**

합성 기준 W400 / L300 / H250 / CBM 0.03:

- 0/30/45/90° 회전 — extents 복원 (수학 tol 예: ±15mm **알고리즘용**, 기기 tol 별도)
- 노이즈·면 1개 누락·바닥 포함·배경·이중 박스·비박스 → **dims null 또는 BOX_NOT_DETECTED**
- Engine: min frames 미만, tracking 문자열 거부
- Intrinsics scale 단위 테스트 (알려진 K로 round-trip)

허용오차 표현: “합성 검증용 ±Xmm” ≠ “실기기 ±Xmm 보장”.

---

## 11–12. 발견된 버그 / 심각도 목록

### CRITICAL

| ID | 문제 | 위치 | 원인 | 상황 | 영향 | 권장 |
|---|---|---|---|---|---|---|
| C1 | 다중 객체 시 최대 클러스터를 박스로 확정 | `BoxTargetSegmenter.largestCluster` / `segment` | 크기만으로 선택 | 박스 2개, 큰 배경 | **잘못된 W/L/H** | 타깃 록/중앙 가중/사용자 확정; 불확실 시 치수 비노출 |
| C2 | 좌표계 스케일만으로 Depth–Texture 정합 | `DepthPointCloudGenerator.scaleIntrinsicsToDepth` | crop/`transformCoordinates2d` 미사용 | aspect/crop 기기 | **체계적 미터 오차** | 공식 2D 변환 API + 기기 캘리브 |

### HIGH

| ID | 문제 | 위치 | 영향 | 권장 |
|---|---|---|---|---|
| H1 | 3면 미관측인데 OBB 치수 산출 | `MeasurementEngine.measure` | 과소/왜곡 치수 | 면 커버리지 게이트; 미달 시 dims=null |
| H2 | Height 미해결·LOW_CONF에도 dims 노출 | `MeasurementEngine` L190–207 | 잘못된 확정감 | READY일 때만 숫자 노출 |
| H3 | `centralCropFraction` 미사용 | `MeasurementConfig` vs Segmenter | 오프센터/배경 오검출 | 구현하거나 설정 제거 |
| H4 | 불규칙 물체→직육면체 가정 | OBB `assumedCuboid=true` | 허위 치수 | 형상 검증(직교·면비) |
| H5 | 누적 오염(이동/새 물체) | `MultiFrameAccumulator` | 치수 드리프트 | 리셋·모션 게이트 |

### MEDIUM

| ID | 문제 | 위치 |
|---|---|---|
| M1 | Percentile로 extent 축소 | `BoxGeometryEstimator` |
| M2 | ingest 조기 MEASUREMENT_READY | `MeasurementEngine.ingest` |
| M3 | acceptedFrames 카운터 의미 | `MultiFrameAccumulator` |
| M4 | Segment O(n²) 성능 | `largestCluster` |
| M5 | Plane area AABB 근사 | `PlaneDetector.estimateArea` |
| M6 | 테스트 tol 과도 (±40mm) | `MeasurementMathTest` |

### LOW

| ID | 문제 |
|---|---|
| L1 | Segment 내부 status=READY 오해 |
| L2 | 예외 swallow |
| L3 | W/L 명명 관례 |

---

## 13. 실제 기기에서만 검증 가능한 항목

- textureIntrinsics 스케일 vs `transformCoordinates2d`의 **실측 오차**
- Depth 해상도·crop·디스플레이 회전 조합
- Y축 부호와 중력 정렬의 실효성
- ToF/모션 Depth 품질, valid ratio
- 줄자 대비 W/L/H/CBM
- GL 스레드 ingest 프레임 드롭·발열
- 갤럭시 기종별 Depth 지원 편차

---

## 14. 수정 권장 순서

1. **C2** 좌표 변환 정합 (`transformCoordinates2d` 등) + 알려진 타깃 실측  
2. **H2** READY일 때만 치수 숫자 노출  
3. **H1** 관측 면/커버리지 게이트  
4. **C1/H3/H4** Segmentation·타깃 검증 강화  
5. **H5** Multi-frame 리셋/오염 방지  
6. 테스트 확대 (섹션 10)  
7. 그 후 PHASE 7 (실기기 프로토콜/제품화)

---

## 15. PHASE 7 진입 가능 여부

### **B. 조건부 통과 — 일부 수정 후 PHASE 7 진행**

| 근거 | |
|---|---|
| 통과 측면 | 파이프라인 존재, close()/TRACKING 가드, CBM 수식, confidence≠정확도 구분, 합성 테스트 통과 |
| 미통과 측면 | 좌표 정합 미검증, 오검출·미관측 면에서도 치수 가능 |

**PHASE 7(실기기 대규모 검증/연동) 전에** 최소한 **C2, H1, H2** 수정과 회귀 테스트를 권장한다.  
수정 없이 PHASE 7에 들어가면 “앱이 숫자를 낸다”는 것과 “치수가 맞다”를 혼동할 위험이 크다.

---

## 변경 파일

| 파일 | 변경 |
|---|---|
| `PHASE_6_AUDIT_REPORT.md` | **신규 (본 보고서만)** |
| Kotlin / 테스트 / Gradle / APK | **변경 없음** |
