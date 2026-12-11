# PHASE 7-A.1 — ARCore Timestamp Integrity, Measurement Concurrency & Build Verification

**작성일:** 2026-12-07  
**알고리즘 버전:** `phase7a1-integrity-v1`  
**versionName:** `0.7.1-phase7a1` / **versionCode:** `2`

---

## A. 저장소 정보

| 항목 | 값 | 태그 |
|---|---|---|
| Root | `C:\Users\YHE\Desktop\OnNode_Dual_Platform_Depth_PoC` | `[FACT]` |
| remote | `https://github.com/woojae0102-beep/Onnode_Camera.git` | `[FACT]` |
| Branch | `main` (tracks `origin/main`) | `[FACT]` |
| 작업 시작 HEAD | `888c1446e74f2c4602f5616457fd76445dad7c55` (PHASE 6.5 commit) | `[FACT]` |
| 작업 종료 HEAD | `888c1446e74f2c4602f5616457fd76445dad7c55` (커밋 요청 없음 → working tree에 7-A/7-A.1 변경 유지) | `[FACT]` |
| applicationId | `com.onnode.depthpoc` | `[FACT]` |
| PHASE 7-A 반영 | BackgroundRenderer, FrameDiagnostics, live measure, TimestampGate SAME_FRAME_ALIGNED, engine 연결 소스에 존재 | `[FACT]` |

### 변경 파일 (working tree)

**수정**
- `android/app/build.gradle.kts` — versionCode 2 / versionName `0.7.1-phase7a1`
- `android/app/src/main/java/com/onnode/depthpoc/measure/TimestampGate.kt` — 공식 API 근거 문서화, 정책 유지
- `android/app/src/main/java/com/onnode/depthpoc/measure/MeasurementEngine.kt` — snapshot/publish 동시성 가드
- `android/app/src/main/java/com/onnode/depthpoc/measure/MeasurementConfig.kt` — ALGORITHM_VERSION
- `android/app/src/main/java/com/onnode/depthpoc/ui/MainActivity.kt` — stale session discard
- `android/app/src/main/java/com/onnode/depthpoc/ar/ArCoreSessionManager.kt` — (PHASE 7-A 잔여)
- `android/app/src/main/res/layout/activity_main.xml`, `strings.xml` — (PHASE 7-A 잔여, 디자인 재설계 없음)
- `android/app/src/test/.../MeasurementReliabilityTest.kt` — timestamp/concurrency 테스트 추가

**신규 (미추적 포함)**
- `android/app/src/main/java/com/onnode/depthpoc/ar/BackgroundRenderer.kt`
- `android/app/src/main/java/com/onnode/depthpoc/ar/FrameDiagnostics.kt`
- `PHASE_7A_CORE_INTEGRATION_REPORT.md`
- `apk-output/OnNodeDepthPoC-PHASE7A1-debug.apk`
- `docs/PHASE_7A1_INTEGRITY_REPORT.md` (본 문서)

OnNode Logistics OS / PWA / FastAPI / iOS **미수정**. `[FACT]`

---

## B. Timestamp 검증

### 공식 API 근거 `[FACT]`

출처:
- https://developers.google.com/ar/reference/java/com/google/ar/core/Frame
- https://developers.google.com/ar/develop/java/depth/developer-guide

| API | 문서 요지 |
|---|---|
| `Frame.getTimestamp()` | 이미지 캡처 시각, **nanoseconds**. time base는 명시적으로 정의되지 않으나 `System.nanoTime()`과 유사할 가능성. |
| `Frame.acquireDepthImage16Bits()` | **current frame에 대응하는** depth Android Image. Pose/Intrinsics와 함께 해당 Frame에서 사용. |
| `Frame.acquireRawDepthImage16Bits()` | Raw depth; 새 추정 ~10Hz, 사이 프레임은 **3D reprojection**. 신규 여부 판별은 `Image.getTimestamp()` 비교. **이 규칙을 smooth Depth16에 적용하지 않음.** |

PoC 경로는 `DepthAcquisition` → `frame.acquireDepthImage16Bits()`만 사용. Raw reprojection 규칙을 Depth16에 이식하지 않음. `[FACT]`

### 호출 경로 `[FACT]`

```text
Session.update()
 → 동일 Frame
 → DepthAcquisition.acquire(frame) → acquireDepthImage16Bits()
 → Image.timestamp 보존 (0이면 0 유지, frame.ts로 대체하지 않음)
 → MeasurementEngine.ingest(..., frameTimestampNs, depthTimestampNs)
 → TimestampGate.check(..., acquiredFromSameFrame = true)
 → (ok) DepthFilter → DepthPointCloudGenerator(동일 Frame pose/intrinsics)
 → MultiFrameAccumulator.addFrame
 → Worker: measure() snapshot
```

### Frame / Depth timestamp 단위·기준

| 항목 | 결과 | 태그 |
|---|---|---|
| 단위 | 양쪽 모두 nanoseconds로 전달·비교 | `[FACT]` 코드 |
| Frame.timestamp | ARCore Frame API ns | `[FACT]` 문서+코드 |
| Image.timestamp | `depthImage.timestamp` 원값 | `[FACT]` 코드 |
| 시간 기준 동질성 | 동일 ARCore 세션 내 Frame/Image timestamp 비교는 문서상 허용되는 관행; absolute epoch 보장 없음 | `[ASSUMPTION]` time base 동일성 / `[FACT]` 비교는 ns 차이(skew) |
| 실기기 Frame↔Depth skew 로그 | 본 작업에서 Galaxy 실측 없음 | `[NOT VERIFIED]` / `[DEVICE]` 미실시 |

### 기존 정책 검토 및 결정

정책 (유지):

1. timestamp ≤ 0 → `REJECT_UNVERIFIABLE`
2. skew ≤ 50ms (`maxDepthPoseSkewNs`) → `ACCEPT`
3. skew > 50ms + **same Frame acquireDepthImage16Bits** → `ACCEPT_SAME_FRAME_ALIGNED` (값 덮어쓰지 않음, skew 기록)
4. skew > 50ms + not same Frame → `REJECT_MISMATCH`

**유지 이유 `[FACT]`:**  
공식 API가 Depth16이 acquiring Frame에 **corresponds**한다고 명시하므로, same-Frame 획득이면 Pose/Depth 조합은 정당하다. Raw Depth의 “이전 데이터 재투영” 설명을 Depth16에 적용하지 않는다. timestamp 이상(큰 skew, ≤0)은 게이트/진단으로 남긴다. wall-clock 치환·게이트 비활성화·다른 Frame 조합은 하지 않는다.

### 수정하지 않은 이유

정책 자체는 PHASE 7-A와 일치하며 API와 모순되지 않아 **로직 변경 없음**. TimestampGate에 공식 API 구분 주석만 강화. `[FACT]`

### Unit 테스트 Decision 매트릭스 `[FACT]`

| 케이스 | Decision |
|---|---|
| 동일 Frame + 정상 skew | ACCEPT |
| 동일 Frame + 50ms 초과 | ACCEPT_SAME_FRAME_ALIGNED |
| 동일 Frame + timestamp 0 | REJECT_UNVERIFIABLE |
| 서로 다른 Frame + 정상 skew | ACCEPT |
| 서로 다른 Frame + 50ms 초과 | REJECT_MISMATCH |
| 단위 오전달(ms vs ns) + same Frame | ACCEPT_SAME_FRAME_ALIGNED (skew 거대, 대응관계는 API) |
| 단위 오전달 + different Frame | REJECT_MISMATCH |
| Depth 획득 실패 | ingest 미호출 / INSUFFICIENT_DEPTH 경로 (엔진) |

---

## C. 동시성 검증

### 실행 구조 `[FACT]`

| 경로 | 스레드 | 동작 |
|---|---|---|
| ingest | GL / Frame callback | TimestampGate → filter/unproject(락 밖) → accumulator.addFrame(락 안) |
| measure | Worker (단발 `measureBusy` CAS) | snapshot(락) → 중연산(락 밖) → publish(락, sessionId 검증) |
| save | Worker | measure + `canPersistFinalDimensions` (sessionId 일치) |

### 공유 데이터 `[FACT]`

- `MeasurementEngine.lock`으로 sessionId / sessionValid / sessionPhase / accumulator / extents / lastReady·Live 보호
- `MultiFrameAccumulator` 메서드는 `@Synchronized` (이중 보호, GL 장기 차단은 merge 스냅샷 길이로 제한)

### 발견한 Race / 위험

| 이슈 | 조치 | 태그 |
|---|---|---|
| measure 중 ingest가 cloud 변경 | MeasureSnapshot으로 포인트 복사 후 연산 | `[FACT]` |
| measure 중 Session Reset / Tracking LOST | publish 시 sessionId 불일치 또는 READY+!valid → STALE, dims null | `[FACT]` |
| 늦은 Worker 결과가 UI READY 덮어쓰기 | MainActivity: sessionId/`STALE_SESSION` 필터 | `[FACT]` |
| Save와 주기 measure 겹침 | `canPersistFinalDimensions` session 일치 필수; measureBusy로 주기 중복 억제 | `[FACT]` |
| Worker 큐 적체 | `measureBusy` CAS — 실행 중이면 추가 스케줄 안 함 | `[FACT]` |

### 테스트 결과 `[FACT]`

- `concurrency_ingestAndMeasure_noCrash_andConsistentSession`
- `concurrency_resetDuringMeasure_discardsStaleReady`
- `concurrency_trackingLostDuringMeasure_blocksPersist`
- `concurrency_latePreviousSessionResult_notPersistable`
- `concurrency_saveAndWorkerMeasure_sessionConsistent`

전부 통과 (아래 E).

---

## D. 데이터 무결성

| 항목 | 상태 | 태그 |
|---|---|---|
| Depth/Pose 동일 Frame | DepthAcquisition + ingest가 동일 `Frame` 사용; `acquiredFromSameFrame=true` | `[FACT]` |
| Intrinsics ↔ Depth 해상도 | 기존 `DepthPointCloudGenerator` + textureIntrinsics 스케일 (6.5/7-A) | `[FACT]` |
| ByteBuffer / stride | `Depth16BufferReader` rowStride/pixelStride | `[FACT]` |
| Image.close() | `DepthAcquisition` finally 경로 | `[FACT]` |
| 무효 Depth 누적 방지 | filter + TimestampGate reject 시 addFrame 없음 | `[FACT]` |
| acceptedFrames | Accumulator 승인 프레임 수 | `[FACT]` |
| READY 게이트 | min frames/points, segmentation, planes, height, CV, confidence — 완화 없음 | `[FACT]` |
| Save 시 session 일치 | `canPersistFinalDimensions` | `[FACT]` |
| 실기기 Depth/Pose skew | Galaxy 미실행 | `[DEVICE]` 미실시 / `[NOT VERIFIED]` |

---

## E. 테스트 결과

| 항목 | 값 | 태그 |
|---|---|---|
| 명령 | `./gradlew :app:testDebugUnitTest` (JDK 17) | `[FACT]` |
| MeasurementMathTest | 9 / 0 fail | `[FACT]` |
| MeasurementReliabilityTest | 31 / 0 fail | `[FACT]` |
| **합계** | **40 tests, 0 failures, 0 errors** | `[FACT]` |
| 신규 테스트 | Timestamp 추가 3 + Concurrency 5 (기존 대비 Reliability 확장) | `[FACT]` |
| assembleDebug | **BUILD SUCCESSFUL** | `[FACT]` |

READY 조건을 낮추거나 테스트를 무력화하지 않음. `[FACT]`

---

## F. APK 정보

| 항목 | 값 | 태그 |
|---|---|---|
| Gradle 출력 | `android/app/build/outputs/apk/debug/app-debug.apk` | `[FACT]` |
| 배포 복사본 | `apk-output/OnNodeDepthPoC-PHASE7A1-debug.apk` | `[FACT]` |
| 파일 크기 | 7,350,583 bytes | `[FACT]` |
| SHA-256 | `4106EE24D1F451E5E43D046865729E4B9B272EB3CA184DEEABC94B50667253D7` | `[FACT]` |
| applicationId | `com.onnode.depthpoc` | `[FACT]` aapt |
| versionCode | `2` | `[FACT]` aapt |
| versionName | `0.7.1-phase7a1` | `[FACT]` aapt |

PHASE 7-A APK(`versionCode=1`) 위에 업데이트 설치 가능하도록 versionCode를 2로 증가. `[FACT]`

---

## G. 미해결 문제

### 코드에서 해결한 항목 `[FACT]`
- TimestampGate ↔ 공식 Depth16 vs Raw 구분 문서화 및 정책 유지
- MeasurementEngine snapshot/publish로 ingest↔measure race 완화
- Session 변경/Tracking LOST 후 stale READY publish·UI 표시·Save 차단
- Unit test 전체 통과 + APK 빌드/버전/해시 검증

### 실기기 확인이 필요한 항목 `[DEVICE]` / `[NOT VERIFIED]`
- 실제 Galaxy에서 Frame.timestamp vs Depth Image.timestamp skew 분포
- ACCEPT_SAME_FRAME_ALIGNED 발생 빈도 및 측정 품질 영향
- GL 프레임레이트 대비 measure 주기 체감 지연
- APK 설치·카메라·Depth 획득 end-to-end

### 정확도 검증이 필요한 항목 `[NOT VERIFIED]`
- 실측 박스 대비 W/L/H/CBM 오차 (본 단계에서 수치 주장 없음)
- 다각도·조명·반사 표면 시나리오

---

## 완료 기준 체크

| # | 조건 | 결과 |
|---|---|---|
| 1 | Timestamp 처리 ↔ 공식 API | **충족** `[FACT]` |
| 2 | 동일 Frame Depth/Pose/Intrinsics | **충족** (코드 경로) `[FACT]`; 실기기 `[NOT VERIFIED]` |
| 3 | ingest/measure/save 동시성 | **충족** (가드+테스트) `[FACT]` |
| 4 | Session 변경 후 이전 결과 무효 | **충족** `[FACT]` |
| 5 | READY 안전장치 유지 | **충족** `[FACT]` |
| 6 | Unit Test 전체 통과 | **충족** 40/40 `[FACT]` |
| 7 | APK 빌드 성공 | **충족** `[FACT]` |
| 8 | APK 버전·SHA-256 | **충족** `[FACT]` |
| 9 | 최종 보고서 | **본 문서** `[FACT]` |

**PHASE 7-A.1 완료로 판정.** PHASE 7-B UI 작업은 시작하지 않음.
