# PHASE 8-D.1.2 — Storage Queue Drain, Finalization Barrier & Export Consistency Audit Report

- **작성일:** 2026-12-11 `[FACT]`
- **프로젝트 경로:** `C:\Users\YHE\Desktop\OnNode_Dual_Platform_Depth_PoC` `[FACT]`
- **기준 버전 변경:** `versionCode = 12 (0.9.7-phase8d1.1)` → **`versionCode = 13 (0.9.8-phase8d1.2)`** (실제 P0/P1 경쟁 조건 수정에 따른 버전 정책 준수) `[FACT]`
- **applicationId:** `com.onnode.depthpoc` `[FACT]`
- **검증 범위:** Storage Worker / Control Worker 간 실행 순서, Stop 시 Queue Drain Barrier, Normal Stop vs Reset 분리, Session 중첩 격리, Finalization 완료 전 Export 차단, ZIP 내부/외부 체크섬 일관성 `[CODE AUDITED]`
- **최종 판단:** **`B. FIELD CAPTURE READY WITH LIMITATIONS`** — 코드 감사 및 결정적 스레드 동기화 테스트(`209/209 PASS`)를 통해 정상 종료 Drain Barrier와 데이터 무결성 보장을 확인했으나, Galaxy 실기기 실행·ARCore/OpenCV 실기기 런타임·Sharesheet 외부 수신은 아직 미실행(`[NOT TESTED]`)이므로 제한 사항을 명시한 상태로 안전하게 현장 데이터 수집을 진행할 수 있음.

---

## 1. Git 시작/종료 상태 `[FACT]`

| 항목 | 시작 상태 (감사 착수 시) | 종료 상태 (감사·수정·빌드 완료 시) |
|---|---|---|
| Branch | `main` | `main` |
| HEAD Commit | `888c1446e74f2c4602f5616457fd76445dad7c55` | `888c1446e74f2c4602f5616457fd76445dad7c55` |
| 파괴적 Git 명령 (`reset/checkout/clean/stash`) | 미실행 | 미실행 |
| 기존 미커밋 작업물 (PHASE 7-A ~ 8-D.1.1) | 보존 | 보존 |
| 기존 APK 보존 | `apk-output/` 내 기존 19종 APK 존재 | 기존 19종 APK 무변경 보존 + 신규 PHASE 8-D.1.2 APK 2종 추가 (총 21종) |
| 보호 대상 파일 (`MeasurementEngine.kt`, `TimestampGate.kt`, `MeasurementContract.kt`, `DepthAcquisition.kt`, `MeasurementResultWriter.kt`, `ArCoreSessionManager.kt`, `MainActivity.kt`, 기존 XML UI, `fusion/`, `corner/`, `multiframe/`, PWA) | 기준 유지 | **0줄 변경** |

---

## 2. 실제 코드 호출 경로 `[CODE AUDITED]`

PHASE 8-D.1.2 감사 및 수정 후 전체 캡처→저장→종료→확정→ZIP Export→무결성 검증 호출 경로는 다음과 같다.

```
[GL Thread — AndroidDiagnosticArCoreBridge.onDrawFrame]
  └─ DeviceValidationDebugActivity.handleLiveArFrame(frame, arCoreSessionId)
       ├─ DeviceFrameCapture.captureFromArCoreFrame(...)   // Y/U/V + Depth16 ByteArray 깊은 복사 후 Image.close() 즉시 완료
       └─ DiagnosticCapturePipeline.submitFrame(captured, gen)
            ├─ synchronized(pipelineLock): phase == CAPTURING, generation/session 일치, maxCapturedFrames 검증
            ├─ ctx.pendingAcceptedTasks++  (큐 제출 전 선증가)
            └─ workerExecutor.execute(SessionFrameTask(ctx))  // Bounded ArrayBlockingQueue(4) + AbortPolicy
                 └─ (실패 시 onAcceptedTaskFinishedLocked + droppedQueueFull++)

[Storage Worker — phase8d-storage-worker (Single Thread)]
  └─ DiagnosticCapturePipeline.executeAcceptedFrameOnStorageWorker(ctx, frame)
       ├─ INVALIDATED / shutDown / prior writeFailure 검사
       ├─ ctx.session.acceptDrainingFrame(frame)           // CAPTURING 또는 STOPPING(이미 접수된 프레임)만 허용
       ├─ ctx.poseDiag.record(frame)
       ├─ DeviceRgbDepthAlignmentDiagnostic.analyze(frame)
       ├─ ctx.storage.writeFrame(frame, alignReport)       // @Synchronized, isFinalized==true 시 거부, 실패 시 부분 파일 롤백
       └─ finally: synchronized(pipelineLock) { onAcceptedTaskFinishedLocked(ctx) }
            └─ pendingAcceptedTasks == 0 && phase != CAPTURING → ctx.drainLatch.countDown()

[UI / Main Thread — Normal Stop]
  └─ DeviceValidationDebugActivity.stopCaptureSession()
       └─ DiagnosticCapturePipeline.stopAndFinalize(...)   // 즉시 반환 (UI/GL 스레드 블로킹 0ms)
            ├─ synchronized(pipelineLock):
            │    ctx.session.stopCapture()                 // state = STOPPING
            │    ctx.phase = STOPPING_DRAIN                // 신규 프레임 제출 즉시 차단
            │    generationSeq.incrementAndGet()
            │    activeContext = null                      // 후속 세션 시작과 완전 분리
            │    if (pendingAcceptedTasks == 0) ctx.drainLatch.countDown()
            └─ controlExecutor.execute { runDrainAndFinalizeOnControlWorker(ctx, ...) }

[Control Worker — phase8d-control-worker (Single Thread FIFO)]
  ├─ 1. ctx.drainLatch.await()                             // 모든 접수 프레임 저장 완료까지 대기 (Drain Barrier)
  ├─ 2. INVALIDATED / shutDown 검사 → phase = FINALIZING
  ├─ 3. writeFailureCount > 0 || storage.failedWrites() > 0 검사
  │      └─ 실패 존재 시 FINALIZED_FAILED, exportAllowed = false, onCompleted(false, ...) (성공 위장 금지)
  ├─ 4. ctx.storage.finalizeSession(...)                   // Drain 완료 후 확정 통계 스냅샷 반영
  │      ├─ diagnostics/pose_summary.json
  │      ├─ diagnostics/timestamp_summary.json
  │      ├─ ground_truth.json
  │      ├─ manifest.json
  │      └─ checksums.sha256 (.tmp 작성 후 원자적 커밋) → isFinalized = true
  ├─ 5. fin.ok == true → phase = FINALIZED_OK, exportAllowed = true, session.markCompleted()
  └─ 6. (사용자 Export 요청 시) DiagnosticCapturePipeline.exportSession(sid, outDir)
         ├─ phase == FINALIZED_OK && exportAllowed && storage.isFinalized 이중 검증
         ├─ DeviceCaptureExporter.exportSessionToZip(...)  // manifest.json + checksums.sha256 필수 확인, 8KB 스트리밍
         └─ DeviceCaptureExporter.verifyExportedZip(...)   // 외부 ZIP SHA-256 + 내부 전 파일 양방향 체크섬 검증
```

---

## 3. Storage Worker / Control Worker 작업 순서 `[CODE AUDITED]`

| 단계 | 작업 | 실행 스레드 | 선행 보장 (Happens-Before) |
|---|---|---|---|
| 1 | `submitFrame()` 접수 및 `pendingAcceptedTasks++` | GL / 호출 스레드 | `pipelineLock` 보유 상태에서 `CAPTURING` 검증 및 `workerExecutor.execute()` 완료 |
| 2 | 프레임 진단 + Raw Y/U/V·Depth16 + `frames.jsonl` 저장 | `phase8d-storage-worker` | FIFO 단일 스레드 순차 실행, `finally`에서 `pendingAcceptedTasks--` |
| 3 | `stopAndFinalize()` 호출 (신규 프레임 차단) | Main / 호출 스레드 | `pipelineLock`으로 `STOPPING_DRAIN` 전환, 이후 모든 `submitFrame()`은 즉시 `false` 반환 |
| 4 | Queue Drain 대기 (`ctx.drainLatch.await()`) | `phase8d-control-worker` | `pendingAcceptedTasks == 0` 시점에만 해제 (실행 중 + 대기 중 접수 프레임 100% 완료 후 해제) |
| 5 | `storage.finalizeSession()` (`manifest.json` → `checksums.sha256`) | `phase8d-control-worker` | Drain 해제 이후에만 진입; Storage Worker와 파일/모니터 경합 0건 |
| 6 | Export 허용 전환 (`FINALIZED_OK`, `exportAllowed = true`) | `phase8d-control-worker` | `checksums.sha256` 원자적 커밋 및 `storage.isFinalized = true` 이후에만 전환 |
| 7 | `exportSession()` (ZIP 생성 + 양방향 무결성 검증) | `phase8d-control-worker` | 단일 FIFO `controlExecutor` + `FINALIZED_OK` 가드로 Finalization 이전 실행 원천 차단 |

- **교착 상태(Deadlock) 부재 증명 `[CODE AUDITED]`:**
  - `pipelineLock`은 순수 메모리 상태 전이(마이크로초)에만 보유되며 I/O·콜백·`drainLatch.await()` 중에는 절대 보유하지 않는다.
  - `workerExecutor`는 `controlExecutor`를 절대 대기하지 않는다.
  - `controlExecutor`만 `ctx.drainLatch.await()`를 수행하며, `workerExecutor`의 모든 접수 작업은 `finally`에서 예외 여부와 무관하게 `pendingAcceptedTasks--`를 실행하고, `resetAndInvalidate()` / `shutdownAndAwait()`로 큐에서 제거된 작업도 즉시 차감하므로 무한 대기 경로가 존재하지 않는다.
  - Main/GL 스레드에서는 `awaitTermination()`이나 `drainLatch.await()`를 호출하지 않는다(`onDestroy()`의 기존 `shutdownAndAwait(1500L)` 제외).

---

## 4. Stop 시 Queue Drain 보장 여부 `[CODE AUDITED]` `[TEST PASS]`

### 감사 전(PHASE 8-D.1.1) 결함 상태
- `stopAndFinalize()`가 즉시 `capturingActive = false` 및 `generationSeq++`를 수행하고 곧바로 `controlExecutor`에 `storage.finalizeSession()`을 제출했다.
- 결과적으로:
  1. `workerExecutor`에서 `writeFrame()` 진입 전(진단 계산 중)이던 프레임보다 `controlExecutor`의 `finalizeSession()`이 먼저 실행되어, **확정된 `manifest.json`/`checksums.sha256` 뒤에 지연 프레임이 덮어쓰기·누락되는 경쟁 조건**이 존재했다.
  2. 이미 `submitFrame() == true`로 정상 접수되어 큐에 대기 중이던 프레임들이 `generationSeq` 불일치 및 `session.state == STOPPING` 검사에 걸려 **강제 드롭**되었다.
  3. 드롭 통계(`droppedQueueFull`, `droppedStaleOrStopped`)가 큐 처리 완료 전에 스냅샷되어 `manifest.json`의 프레임 수와 실제 제출 수가 불일치했다.

### 수정 후(PHASE 8-D.1.2) 보장 상태
- 기대 순서 **`Accept New Frames OFF → Drain Accepted Storage Jobs → Finalize Manifest → Finalize Checksums → Export Allowed`**가 코드 및 동기화 배리어(`ctx.pendingAcceptedTasks` + `ctx.drainLatch`)로 엄격히 보장된다.
- Queue Full 상태에서 `stopAndFinalize()`가 호출되어도 큐 슬롯을 소비하는 Sentinel Runnable을 쓰지 않고 `CountDownLatch` 배리어를 사용하므로 `RejectedExecutionException` 없이 모든 접수 프레임(실행 중 1건 + 큐 대기 최대 4건)을 100% 저장 완료한 뒤 Finalization을 수행한다.
- `T01`, `T02`, `T03`, `T04`, `T05`에서 결정적 `CountDownLatch`/`Semaphore`로 입증 완료 `[TEST PASS]`.

---

## 5. Reset과 Normal Stop의 동작 차이 `[CODE AUDITED]` `[TEST PASS]`

| 비교 항목 | Normal Stop (`stopAndFinalize()`) | Reset / Session Invalidation (`resetAndInvalidate()`) |
|---|---|---|
| 목적 | 이미 정상 접수된 프레임을 손실 없이 저장하고 세션을 확정 | 이전 세션의 미완료 작업을 무효화하여 새 세션 오염 방지 |
| 전이 상태 | `CAPTURING → STOPPING_DRAIN → FINALIZING → FINALIZED_OK \| FINALIZED_FAILED` | `CAPTURING / STOPPING_DRAIN → INVALIDATED` |
| 신규 프레임 제출 | 즉시 차단 (`false`, `droppedStaleOrStopped++`) | 즉시 차단 (`false`, `generationSeq++`) |
| 큐 대기 중 접수 프레임 | **보존·전량 드레인 후 저장** (`acceptDrainingFrame`) | **해당 세션 작업만 큐에서 제거 및 `droppedInvalidated` 기록** |
| 실행 중 Storage 작업 | 완료까지 `controlExecutor`가 `drainLatch.await()`로 대기 | `INVALIDATED` 재확인 시 즉시 중단; 이미 디스크 쓰기 진입 시에도 이전 세션 전용 `SessionContext` 디렉터리만 접근(새 세션 격리) |
| Finalization / Manifest | Drain 완료 후 정확 통계로 생성 (쓰기 실패 시 `FINALIZED_FAILED`) | 실행하지 않음 (`exportAllowed = false`, 새 세션 Manifest 덮어쓰기 원천 차단) |
| 후속 세션 중첩 | `activeContext = null` 분리로 Session A Finalize와 Session B Capture 동시 진행 시에도 파일·통계·Manifest 완전 독립 (`T08`) | `activeContext = null` 및 새 `SessionContext` 생성으로 Session A 작업의 Session B 유입 0건 (`T07`) |

---

## 6. 발견한 경쟁 조건 및 심각도 `[CODE AUDITED]`

| 심각도 | ID | 대상 파일 / 위치 | 발견된 경쟁 조건 및 결함 | 조치 |
|---|---|---|---|---|
| **P0 (Critical)** | R-01 | `DiagnosticCapturePipeline.kt` (`stopAndFinalize`) | **Finalization vs In-Flight Frame Race:** 별도 `controlExecutor`가 Storage Worker의 실행 중 프레임이 `storage.writeFrame()` 모니터를 획득하기 전에 `finalizeSession()`을 선점하여 `manifest.json`/`checksums.sha256` 이후에 늦은 프레임이 기록되는 데이터 불일치 | **수정 완료:** `SessionContext` + `pendingAcceptedTasks` + `drainLatch` Drain Barrier 도입 + `storage.isFinalized` 후속 쓰기 차단 |
| **P0 (Critical)** | R-02 | `DiagnosticCapturePipeline.kt` & `DeviceValidationSession.kt` | **Normal Stop 시 접수된 큐 프레임 손실 & 통계 누락:** Stop 시 `generationSeq++`와 `acceptFrame()`의 `CAPTURING` 전용 검사로 인해 이미 정상 접수된 큐 대기 프레임이 폐기되고, 통계가 Drain 전 스냅샷되어 손실 프레임이 기록조차 누락됨 | **수정 완료:** Normal Stop(`STOPPING_DRAIN`)과 Reset(`INVALIDATED`) 분리, `acceptDrainingFrame()` 추가, Drain 완료 후 확정 통계 스냅샷 |
| **P0 (Critical)** | R-03 | `DiagnosticCapturePipeline.kt` & `DeviceValidationDebugActivity.kt` | **Session A 종료와 Session B 시작 중첩 오염:** `DeviceValidationDebugActivity`가 단일 `validationSession`/`poseDiagnostic` 인스턴스를 재사용하고, Pipeline이 공유 필드로 카운터를 관리하여 Session A Finalize 도중 Session B 시작 시 상태/Pose/통계/Export 버튼이 오염됨 | **수정 완료:** Pipeline을 불변 세션별 `SessionContext`로 격리 + Activity에서 세션 시작/리셋마다 신규 `DeviceValidationSession`/`DevicePoseDiagnostic` 인스턴스 생성 |
| **P1 (High)** | R-04 | `DiagnosticCapturePipeline.kt` & `DeviceCaptureStorage.kt` | **Storage 쓰기 실패의 Finalization 성공 위장:** 프레임 저장 실패와 `stopAndFinalize()`가 겹치면 `finalizeSession()`이 성공(`ok = true`)으로 완료·`checksums.sha256` 생성될 수 있음 | **수정 완료:** `ctx.writeFailureCount` 및 `storage.failedWrites()` 검사 추가 → 실패 세션은 `FINALIZED_FAILED` / `PRIOR_STORAGE_WRITE_FAILED`, `checksums.sha256` 미생성, `exportAllowed = false` |
| **P1 (High)** | R-05 | `DiagnosticCapturePipeline.kt` & `DeviceCaptureExporter.kt` & `DeviceValidationDebugActivity.kt` | **Finalization 미완료 상태 Export 허용:** `exportSessionToZip()`이 `manifest.json`만 확인하고 `checksums.sha256` 완료 여부를 검사하지 않아 `manifest.json` 작성 직후~`checksums.sha256` 커밋 전 Export 진입 가능; Pipeline 레벨 Export 가드 부재 | **수정 완료:** `checksums.sha256` `.tmp` 원자적 커밋, `exportSessionToZip()`에 `FINALIZATION_INCOMPLETE` 검사, `DiagnosticCapturePipeline.exportSession()` / `isExportAllowed()` 장벽 추가 |
| **P1 (High)** | R-06 | `DeviceCaptureExporter.kt` (`verifyExportedZip`) | **단방향 체크섬 검증 공백:** `checksums.sha256`에 등재된 파일만 검증하고 ZIP 내부에 `checksums.sha256` 이후 유입된 미등재(orphan) 파일 존재 여부를 검사하지 않음 | **수정 완료:** 양방향 전수 검증 추가 (ZIP 내 모든 비-체크섬 파일이 `checksums.sha256`에 등재되어 있고 스트림 SHA-256이 일치해야만 PASS) |
| **P2 (Medium)** | R-07 | `DiagnosticCapturePipeline.kt` (`resetAndInvalidate`) | **Reset 무효화 프레임 미추적:** `queue.clear()`로 제거된 대기 프레임 수가 진단 통계에 기록되지 않음 | **수정 완료:** 세션별 `SessionFrameTask` 제거 시 `droppedInvalidated` 및 `totalInvalidatedDrops` 정확 집계 |

---

## 7. 수정한 파일과 변경 이유 `[FACT]`

| 구분 | 파일 경로 | 변경 이유 |
|---|---|---|
| 수정 | `android/app/src/main/java/com/onnode/depthpoc/devicevalidation/DiagnosticCapturePipeline.kt` | 불변 `SessionContext`, `PipelineSessionPhase`, `pendingAcceptedTasks` + `drainLatch` Drain Barrier, Normal Stop vs Reset 분리, 쓰기 실패 Finalization 차단, `exportSession()` / `isExportAllowed()` 가드, 결정적 테스트용 `internal` 훅 추가 |
| 수정 | `android/app/src/main/java/com/onnode/depthpoc/devicevalidation/DeviceValidationSession.kt` | 기존 `acceptFrame()`(`CAPTURING` 전용) 100% 유지 + 이미 접수되어 Drain 중인 프레임 전용 `internal fun acceptDrainingFrame()` 추가 |
| 수정 | `android/app/src/main/java/com/onnode/depthpoc/devicevalidation/DeviceCaptureStorage.kt` | `isFinalized`, `failedWriteCount`, `lastWriteError` 추적; 확정 후 `writeFrame()` 차단; 쓰기 실패 세션의 `finalizeSession()` 성공 위장 방지; `checksums.sha256` `.tmp` 원자적 커밋; `submitted_frame_count`/`dropped_max_frames_count`/`dropped_invalidated_count` 기록 |
| 수정 | `android/app/src/main/java/com/onnode/depthpoc/devicevalidation/DeviceCaptureExporter.kt` | `exportSessionToZip()`에 `checksums.sha256` 필수 확인(`FINALIZATION_INCOMPLETE`) 및 `.tmp` 제외; `verifyExportedZip()`에 ZIP 내 미등재 파일 검출(양방향 체크섬 일치) 추가 |
| 수정 | `android/app/src/debug/java/com/onnode/depthpoc/devicevalidation/DeviceValidationDebugActivity.kt` | 세션별 신규 `DeviceValidationSession`/`DevicePoseDiagnostic` 인스턴스 격리, `exportZip()`/`btnExport`를 `capturePipeline.exportSession()` 및 `isExportAllowed()`로 게이팅 (**시각적 디자인·레이아웃·UI 요소 변경 없음**) |
| 수정 | `android/app/build.gradle.kts` | 실제 P0/P1 코드 수정에 따른 버전 정책 준수 (`versionCode = 13`, `versionName = "0.9.8-phase8d1.2"`) |
| 신규 테스트 | `android/app/src/test/java/com/onnode/depthpoc/devicevalidation/FinalizationBarrierRaceAuditTest.kt` | Audit C 필수 10개 결정적 경쟁 조건 테스트 (`T01`–`T10`, `CountDownLatch`/`Semaphore` 동기화) |

---

## 8. 신규 테스트 결과 (`FinalizationBarrierRaceAuditTest`) `[TEST PASS]`

실행 명령: `.\gradlew.bat :app:testDebugUnitTest --rerun-tasks` (JDK 17 `17.0.21.103`) — **10 / 10 PASS (failures=0, errors=0, skipped=0)**

| ID | 테스트 메서드 | 동기화 수단 및 의도적 지연 | 검증 내용 | 결과 |
|---|---|---|---|---|
| **T01** | `t01_stopCalledWhileFirstFrameInFlight_drainsFirstFrameBeforeFinalize` | `CountDownLatch` (`onBeforeFrameWriteHook` 150ms 대기 확인) | 첫 프레임 저장 중 Stop 호출 시 Finalize가 선점하지 않고 프레임 1 저장·체크섬 포함 후 종료 | `[TEST PASS]` |
| **T02** | `t02_stopCalledWithMultipleFramesQueued_drainsAllQueuedFramesWithoutLoss` | `CountDownLatch` (Frame 1 정지 + Frame 2,3,4 큐 적재) | 큐 대기 3프레임 포함 총 4프레임 전량 무손실 저장 후 Finalize | `[TEST PASS]` |
| **T03** | `t03_causalOrdering_finalizationStrictlyStartsAfterAllAcceptedFrameWritesFinish` | `Semaphore(0)` + `CopyOnWriteArrayList` 타임라인 | `WRITE_START_1..WRITE_END_3` 완료 전 `FINALIZE_START` 진입 불가 엄격 인과 순서 증명 | `[TEST PASS]` |
| **T04** | `t04_submitFrameAfterStop_blockedImmediatelyWhileInFlightDrains` | `CountDownLatch` (Frame 1 정지 중 Stop 직후 Frame 2,3 제출) | Stop 직후 신규 제출 즉시 거부 + `dropped_stale_or_stopped_count: 2` 기록 | `[TEST PASS]` |
| **T05** | `t05_queueFullDropsAndAcceptedFrames_reconciledExactlyInManifestAndSummaries` | `CountDownLatch` (`maxQueueCapacity=2`, 3접수 + 2 Queue Full) | `submitted=3`, `stored=3`, `dropped_queue_full=2`, `dropped_stale_or_stopped=0` 100% 정합 | `[TEST PASS]` |
| **T06** | `t06_storageWriteFailureDuringDrain_neverDisguisedAsSuccessfulFinalization` | `CountDownLatch` + `frames.jsonl` 디렉터리 사보타주 (`IOException`) | 저장 실패 시 `ok=false`, `STORAGE_WRITE_FAILED`, `session=FAILED`, `exportAllowed=false`, `checksums.sha256` 미생성, 부분 파일 롤백 | `[TEST PASS]` |
| **T07** | `t07_resetInvalidatesPriorSessionJobs_zeroLeakIntoNewSessionAndCountsInvalidatedDrops` | `CountDownLatch` (Session A 1실행+2대기 중 Reset → Session B 시작) | Session A 3건 무효화(`droppedInvalidated=3`), Session B 디렉터리 오염 0건 | `[TEST PASS]` |
| **T08** | `t08_overlappingSessionAStopAndSessionBStart_strictlyIsolatesFilesAndManifests` | 이중 `CountDownLatch` (Session A Write + Finalize 정지 중 Session B 실행·종료) | Session A/B 파일·`frames.jsonl`·`manifest.json`·`checksums.sha256` 완전 분리 | `[TEST PASS]` |
| **T09** | `t09_zipExportBlockedUntilFinalizationCompletes` | `CountDownLatch` (`onBeforeFinalizeHook` 정지 중 Export 시도) | Finalization 완료 전 Pipeline 및 Exporter 양측 Export 차단 → 완료 후 정상 생성·검증 | `[TEST PASS]` |
| **T10** | `t10_zipInnerChecksumsMatchAllFinalStoredFilesBidirectionally` | `CountDownLatch` (3프레임+GT+Queue Full → Drain → Finalize → Export + Orphan ZIP 주입) | 20/20 내부 파일 양방향 체크섬 일치 + 미등재(orphan) 파일 주입 시 검증 실패 검출 | `[TEST PASS]` |

---

## 9. 전체 회귀 테스트 결과 `[TEST PASS]`

기존 199개 테스트 삭제·완화 0건 + 신규 10개 테스트 추가 = **총 209 / 209 PASS** (`failures = 0`, `errors = 0`, `skipped = 0`)

| 테스트 스위트 | 테스트 수 | 실패 | 오류 | 스킵 | 결과 |
|---|---:|---:|---:|---:|---|
| `com.onnode.depthpoc.corner.RgbBoxCornerDetectionTest` | 12 | 0 | 0 | 0 | `[TEST PASS]` |
| `com.onnode.depthpoc.devicevalidation.CapturePipelineSafetyAuditTest` | 20 | 0 | 0 | 0 | `[TEST PASS]` |
| `com.onnode.depthpoc.devicevalidation.DeviceValidationHarnessTest` | 24 | 0 | 0 | 0 | `[TEST PASS]` |
| `com.onnode.depthpoc.devicevalidation.FinalizationBarrierRaceAuditTest` *(신규)* | 10 | 0 | 0 | 0 | `[TEST PASS]` |
| `com.onnode.depthpoc.devicevalidation.StandaloneGalaxyValidationTest` | 26 | 0 | 0 | 0 | `[TEST PASS]` |
| `com.onnode.depthpoc.fusion.RgbdGeometryFusionTest` | 14 | 0 | 0 | 0 | `[TEST PASS]` |
| `com.onnode.depthpoc.fusion.RgbdHardeningAuditTest` | 18 | 0 | 0 | 0 | `[TEST PASS]` |
| `com.onnode.depthpoc.measure.FrameProvenanceIntegrityTest` | 10 | 0 | 0 | 0 | `[TEST PASS]` |
| `com.onnode.depthpoc.measure.MeasurementMathTest` | 9 | 0 | 0 | 0 | `[TEST PASS]` |
| `com.onnode.depthpoc.measure.MeasurementReliabilityTest` | 32 | 0 | 0 | 0 | `[TEST PASS]` |
| `com.onnode.depthpoc.multiframe.MultiFrameRgbdFusionTest` | 22 | 0 | 0 | 0 | `[TEST PASS]` |
| `com.onnode.depthpoc.ui.UserMeasurementUiTest` | 12 | 0 | 0 | 0 | `[TEST PASS]` |
| **합계** | **209** | **0** | **0** | **0** | **`[TEST PASS]`** |

---

## 10. ARM64 / Universal / AndroidTest APK 및 Release Manifest 검증 결과 `[FACT]`

빌드 명령: `.\gradlew.bat :app:assembleDebug :app:assembleDebugAndroidTest :app:processReleaseMainManifest` (BUILD SUCCESSFUL)

| 산출물 | 경로 | 크기 (Bytes) | SHA-256 |
|---|---|---:|---|
| **Debug ARM64 APK** | `apk-output/OnNodeDepthPoC-PHASE8D1_2-arm64-debug.apk` | `29,350,399` | `0BE1BFF30551835C79315FCBD32FDAC76A01965C1F678D0735CEF2C9EF24178A` |
| **Debug Universal APK** | `apk-output/OnNodeDepthPoC-PHASE8D1_2-universal-debug.apk` | `143,366,723` | `F0ABED7B7EF1CC47B87D5175884678D29926691B20F0C702FB86B50CB1952CFB` |
| **AndroidTest APK** | `android/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk` | `366,594` | `6F3B9AC3C7EC3A678AD574E6431B9AD53C3C8708D7C32C612BF346D76EC95DAB` |

- **Release 병합 매니페스트 격리 확인 (`app/build/intermediates/merged_manifest/release/processReleaseMainManifest/AndroidManifest.xml`) `[FACT]`:**
  - `DeviceValidationDebugActivity` 포함 여부: **`False`**
  - `debugvalidation.fileprovider` 포함 여부: **`False`**
  - `MainActivity` 포함 여부: **`True`**
  - `android:versionCode="13"`: **`True`**
  - `android:versionName="0.9.8-phase8d1.2"`: **`True`**

---

## 11. 남아 있는 미검증 사항 및 최종 판단

### 미검증 / 제한 사항
1. **Galaxy 실기기 설치·실행 및 현장 데이터 수집:** `[NOT TESTED]` `[BLOCKED]` (`adb devices -l` 결과 연결 기기 0대; `DEVICE_VERIFIED` 미부여).
2. **실기기 ARCore Depth16 획득률·RGB-Depth 타임스탬프 스큐·실제 Stride/Padding 조합:** `[NOT TESTED]` `[UNCALIBRATED]`.
3. **실기기 OpenCV Native Self-Test 실행 및 `DeviceOpenCvValidationTest` 계측 테스트:** `[NOT TESTED]` `[BLOCKED]`.
4. **Android Sharesheet 실제 외부 앱(카카오톡 / Google Drive 등) ZIP 수신:** `[NOT TESTED]`.
5. **Activity `onDestroy()` 강제 종료 시 대기 상한:** 프로세스가 급격히 파괴될 때는 최대 `1500 ms` 내에서 실행 중인 단일 쓰기만 대기하므로, 사용자가 `Capture Stop` 완료 후 `Export ZIP`을 실행하는 정상 절차를 따라야 함 `[CODE AUDITED]`.
6. **생산용 측정 엔진 격리:** 수집 데이터는 여전히 `DEVICE_CAPTURED_UNVERIFIED` / `DEVICE_UNVERIFIED`로 격리되며, 생산용 `MEASUREMENT_READY` 조건은 변경되지 않았음 `[FACT]`.

### 최종 판단
> **B. `FIELD CAPTURE READY WITH LIMITATIONS`**
>
> PHASE 8-D.1.1에서 발견된 Storage Worker / Control Worker 간 Finalization 선점 경쟁 조건(R-01), Normal Stop 시 접수 프레임 손실(R-02), 세션 중첩 오염(R-03), 쓰기 실패 성공 위장(R-04), Finalization 완료 전 Export 허용(R-05), 단방향 체크섬 검증 공백(R-06)을 모두 최소 수정으로 해결하고, 10개 결정적 경쟁 조건 테스트(`T01–T10`)와 전체 209개 회귀 테스트로 검증했습니다.  
> 실제 Galaxy 하드웨어 검증 전 단계라는 제한 사항을 명시한 상태에서 **`apk-output/OnNodeDepthPoC-PHASE8D1_2-arm64-debug.apk`**를 사용하여 안전하게 현장 원시 데이터 수집을 진행할 수 있습니다.
