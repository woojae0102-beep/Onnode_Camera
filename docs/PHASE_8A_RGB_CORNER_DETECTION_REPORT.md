# PHASE 8-A — RGB-Based Box Corner Detection (Independent Prototype) Report

**작성일:** 2026-12-10  
**versionCode:** `5` / **versionName:** `0.9.0-phase8a`  
**applicationId:** `com.onnode.depthpoc`  
**Git Branch / HEAD:** `main` / `888c1446e74f2c4602f5616457fd76445dad7c55` (기존 PHASE 7-A~7-B 미커밋 작업 유지, 임의 초기화 없음) `[FACT]`

---

## 1. 기존 코드 조사 결과 `[FACT]`

| 조사 항목 | 확인 내용 |
|---|---|
| 1. ARCore Camera Frame 획득 위치 | `ArCoreSessionManager.onDrawFrame()` → `val frame = s.update()` (단일 경로) → `onFrame(result, frame)` → `MainActivity.handleFrame(result, frame)` |
| 2. RGB 영상 → BackgroundRenderer 전달 | `s.setCameraTextureName(tex)`로 GPU `GL_TEXTURE_EXTERNAL_OES` 텍스처에 ARCore가 바인딩, `BackgroundRenderer.draw(frame)`이 `frame.transformDisplayUvCoords()` 후 풀스크린 쿼드 렌더링 |
| 3. CPU 접근 가능한 RGB 이미지 획득 | ARCore `Frame.acquireCameraImage()` (`android.media.Image`, `YUV_420_888`). 별도 카메라 세션을 열지 않고 현재 ARCore Frame에서 직접 획득 |
| 4. 해상도 및 회전 정보 | CPU 이미지 해상도는 기기별(보통 640×480 등). 앱은 `screenOrientation="portrait"` 고정, 회전각은 `CameraCharacteristics.SENSOR_ORIENTATION - displayRotation`으로 산출 (후면 카메라 세로 기준 보통 90°) |
| 5. Frame ↔ Image Timestamp 관계 | `frame.timestamp`와 `image.timestamp`를 각각 보존 기록 (둘 다 ns 단위; 치환/덮어쓰기 없음) |
| 6. OpenCV 사용 여부 | 작업 시작 시 미설치 → `org.opencv:opencv:4.10.0` 추가 |
| 7. Gradle / Kotlin / OpenCV 호환성 | AGP `8.7.2`, Kotlin `2.0.21`, compileSdk `35`, minSdk `24`, JDK `17` — `org.opencv:opencv:4.10.0` (Apache 2.0) 정상 빌드·패키징 확인 |
| 8. GL Thread 영향 | GL Thread에서는 스로틀링(6프레임 주기) + Worker 유휴 시에만 Y-plane(luma) 고속 복사 후 즉시 `image.close()`, 무거운 연산은 전부 Worker Thread로 오프로드 |
| 9. 디버그 정보 표시 위치 | 카메라 영역(`glSurface` / `depthOverlay` 위)에 투명 `CornerDebugOverlayView`, 접을 수 있는 `debugPanel` 내부에 `txtCornerDebug` 추가 (일반 사용자 UI 비노출) |

---

## 2. RGB 이미지 획득 방식 `[FACT]`

- 구현: `android/app/src/main/java/com/onnode/depthpoc/corner/RgbImageAcquisition.kt`
- 기존 `ArCoreSessionManager`의 단일 `Session.update()` Frame을 그대로 전달받아 `frame.acquireCameraImage()` 호출 (별도 카메라 세션 미생성).
- `YUV_420_888`의 Y-plane(8-bit luminance)을 `rowStride`/`pixelStride`를 준수하여 `ByteArray`로 복사한 뒤, `finally` 블록에서 **반드시 `image.close()`** 호출.
- `width`, `height`, `rotationDegrees`, `frameTimestampNs`, `imageTimestampNs`, `sessionId`를 불변 `RgbFrameSnapshot`에 기록.
- `NotYetAvailableException`, `ResourceExhaustedException` 등 모든 예외를 `AcquireOutcome`으로 흡수하여 기존 Depth 측정 파이프라인으로 절대 전파하지 않음.

---

## 3. OpenCV 사용 여부 및 버전 `[FACT]`

- **라이브러리:** `org.opencv:opencv:4.10.0` (Maven Central 공식 Android AAR, Apache 2.0 라이선스)
- **APK 용량 영향:** 멀티 ABI 네이티브 라이브러리(`libopencv_java4.so`, `libc++_shared.so`) 포함으로 Debug APK가 ~7.37MB → **143,087,243 bytes (~136.5 MB)**로 증가.
- **런타임 백엔드 구조:**
  - Android 기기: `OpenCVLoader.initLocal()` 성공 시 **OpenCV 백엔드** (`Imgproc.GaussianBlur`, `Imgproc.Canny`, `Imgproc.dilate`, `Imgproc.findContours`, `Imgproc.approxPolyDP`) 실행 `[DEVICE TEST REQUIRED]`
  - Windows JVM 단위 테스트(Android `.so` 미로드 환경): 동일한 8단계 파이프라인의 **Pure-Kotlin 백엔드**로 자동 폴백하여 실제 픽셀 기반 검출 검증 `[FACT]`
  - 두 백엔드는 기하학적 평가(`QuadCandidateEvaluator`), 꼭짓점 정규화(`CornerOrderNormalizer`), 좌표 변환(`RgbCoordinateMapper`) 코드를 **100% 공유** `[FACT]`

---

## 4. 수정 및 추가된 파일 `[FACT]`

### 신규 추가 (기존 엔진과 완전 독립)
- `android/app/src/main/java/com/onnode/depthpoc/corner/CornerModels.kt`
- `android/app/src/main/java/com/onnode/depthpoc/corner/RgbImageAcquisition.kt`
- `android/app/src/main/java/com/onnode/depthpoc/corner/CornerGeometry.kt`
- `android/app/src/main/java/com/onnode/depthpoc/corner/BoxCornerDetector.kt`
- `android/app/src/main/java/com/onnode/depthpoc/corner/CornerDetectionWorker.kt`
- `android/app/src/main/java/com/onnode/depthpoc/ui/CornerDebugOverlayView.kt`
- `android/app/src/test/java/com/onnode/depthpoc/corner/RgbBoxCornerDetectionTest.kt`
- `docs/PHASE_8A_RGB_CORNER_DETECTION_REPORT.md`

### 최소 수정
- `android/app/build.gradle.kts` — OpenCV `4.10.0` 의존성, `versionCode = 5`, `versionName = "0.9.0-phase8a"`
- `android/app/src/main/res/layout/activity_main.xml` — `CornerDebugOverlayView` 및 `debugPanel` 내 `txtCornerDebug` 추가 (기존 디자인/색상/레이아웃 유지)
- `android/app/src/main/res/values/strings.xml` — `label_corner_wait` 추가
- `android/app/src/main/java/com/onnode/depthpoc/ui/MainActivity.kt` — `CornerDetectionWorker` / `RgbImageAcquisition` / `CornerDebugOverlayView` 연결 (Reset·Tracking LOST 시 코너 결과 무효화)

### 미변경 확인 (PHASE 7-B 보호) `[FACT]`
- `MeasurementEngine.kt`, `TimestampGate.kt`, `MeasurementResultWriter.kt`, `BackgroundRenderer.kt`, `ArCoreSessionManager.kt`, `DepthAcquisition.kt`, `DepthOverlayView.kt`, `DimensionDisplay.kt`, `UserStatusMapper.kt` — **단 한 줄도 수정하지 않음**
- iOS / OnNode Logistics OS 본 프로젝트 — **미수정**

---

## 5. 꼭짓점 인식 알고리즘 `[FACT]`

구현 위치: `corner/BoxCornerDetector.kt`, `corner/CornerGeometry.kt`

1. **전처리**: 8-bit luma 이미지 최대 변 400px 이하 다운샘플 (검출 좌표는 원본 해상도로 복원) + 표준편차 기반 대비 검사 (`stdDev < 12.0` → `LOW_CONTRAST`)
2. **노이즈 제거**: 5×5 Gaussian Blur
3. **Canny Edge Detection**: Sobel 기울기 + Non-Maximum Suppression + 적응형 Double Threshold Hysteresis
4. **외곽선 추출**: 3×3 팽창으로 1px 끊김 보완 후 Contour / Connected-Component 추출
5. **Polygon Approximation**: 다중 epsilon(`0.02~0.045 * perimeter`)으로 Douglas-Peucker 근사
6. **사각형 후보 평가 (`QuadCandidateEvaluator`)**:
   - 볼록성(convexity) 필수
   - 이미지 대비 면적 비율 `3% ~ 85%` (배경 전체·작은 글자 차단)
   - Contour-to-Quad 면적 충실도 `≥ 0.78` (원·타원 등 곡선형 비사각형 차단)
   - 최소 변 길이 `≥ min(W,H) * 8%`, 종횡비 `≤ 4.5`, 대변 길이비 `≥ 0.45` (테이프 띠·극단 왜곡 차단)
   - 내각 일관성 `55° ~ 125°`
   - 변 직선성 `≥ 0.55`
   - Canny 엣지 지지율(연속성) `≥ 0.45`
   - 경계 내외부 밝기 대비 `≥ 10`
   - 이미지 4면 테두리 아티팩트 거부
   - 종합 신뢰도 `≥ 0.50` 미달 시 억지로 4점을 만들지 않고 `selectedRectangle = null` + `rejectionReason` 반환
7. **후보 선택**: 외곽 박스 면을 내부 테이프/라벨보다 우선하도록 신뢰도(0.75) + 면적 비중(0.25) 가중 정렬
8. **꼭짓점 순서 정규화 (`CornerOrderNormalizer`)**: 중심 기준 시계방향 정렬 후 `x+y` 최소점을 0번으로 회전 → 항상 `0:TL → 1:TR → 2:BR → 3:BL`

---

## 6. 좌표계 및 이미지 회전 처리 `[FACT]`

- 검출된 `DetectedCorner(x, y)`는 **원본 RGB 이미지 픽셀 좌표계**(좌상단 원점)로 보관.
- 화면 표시는 `RgbCoordinateMapper.imageToView()`에서 별도 수행:
  - `0° / 90° / 180° / 270°` 회전 변환 적용
  - ARCore 카메라 프리뷰와 동일한 Center-Crop(aspect-fill) 스케일 및 오프셋 적용
- 실기기 화면 비율/센서 방향에서의 시각적 정렬 정밀도는 `[DEVICE TEST REQUIRED]`.

---

## 7. 검출 결과 데이터 구조 `[FACT]`

`corner/CornerModels.kt`:
- `DetectedCorner(x, y, confidence)`
- `DetectedRectangle(corners[4], confidence, boundingArea, sourceFrameTimestamp, imageTimestampNs, imageWidth, imageHeight, rotationDegrees, edgeSupportRatio, angleConsistency, straightnessScore)`
- `CornerDetectionStatus`: `DETECTED`, `NO_CANDIDATE`, `LOW_CONTRAST`, `REJECTED_GEOMETRY`, `IMAGE_UNAVAILABLE`, `ERROR`
- `CornerDetectionResult(detectionStatus, detectedRectangles, selectedRectangle, rejectionReason, processingTimeMs, backendUsed, sessionId, ...)`

---

## 8. Debug Overlay 구현 내용 `[FACT]`

`ui/CornerDebugOverlayView.kt`:
- `DepthOverlayView` 위에 투명 오버레이로 배치 (터치 비차단, 기존 Heatmap 및 카메라 영상 무훼손).
- 표시 내용: 인식된 4개 꼭짓점(노란 원), 번호(`0:TL`, `1:TR`, `2:BR`, `3:BL`), 시안색 사각형 선, 신뢰도, 백엔드, 처리 시간(ms), 검출 상태.
- 검증용 2D Debug Overlay로만 사용하며 3D AR Wireframe 정렬을 주장하지 않음.

---

## 9. Worker 및 Session 안정성 `[FACT]`

`corner/CornerDetectionWorker.kt` + `MainActivity.kt`:
- 단일 스레드 Worker + `AtomicBoolean` busy 가드: 실행 중 들어오는 프레임은 즉시 드롭(`droppedBusyCount` 기록)하여 큐 적체 방지.
- GL Thread 차단 없음: 6프레임 주기 + Worker 유휴 시에만 고속 Y-plane 복사 후 즉시 `Image.close()`.
- Stale 결과 차단: `sessionId` 불일치 또는 이전 `sourceFrameTimestamp` 결과는 폐기(`discardedStaleCount` 기록).
- Session Reset(`다시 측정`) 및 Tracking LOST 시 `cornerWorker.invalidate()` + `cornerDebugOverlay.clear()` 즉시 수행.
- Activity `onDestroy()` 시 `cornerWorker.shutdown()` 호출.

---

## 10. 단위 테스트 결과 `[FACT]`

명령: `./gradlew :app:testDebugUnitTest` (JDK 17) — **BUILD SUCCESSFUL**

| Test Suite | Tests | Failures | Errors |
|---|---:|---:|---:|
| `RgbBoxCornerDetectionTest` (신규) | 11 | 0 | 0 |
| `FrameProvenanceIntegrityTest` | 10 | 0 | 0 |
| `MeasurementMathTest` | 9 | 0 | 0 |
| `MeasurementReliabilityTest` | 32 | 0 | 0 |
| `UserMeasurementUiTest` | 12 | 0 | 0 |
| **합계** | **74** | **0** | **0** |

`RgbBoxCornerDetectionTest` 검증 항목 (11개 테스트):
1. 명확한 사각형 4개 꼭짓점 검출
2. 기울어진 사각형(22°) 4개 꼭짓점 검출
3. 소형/대형 사각형 검출
4. 낮은 대비 이미지 → `LOW_CONTRAST` 거부
5. 원·삼각형 등 비사각형 거부
6. 테이프·인쇄 라벨이 포함된 박스 → 외곽 4꼭짓점 선택
7. 임의 순서 입력에 대한 TL→TR→BR→BL 일관성
8. 0°/90°/180°/270° 좌표 회전 변환
9. Session Reset 후 늦은 Worker 결과 차단
10. Worker 중복 실행 방지 및 큐 적체 차단
11. 이미지 객체 정상/예외 경로 모두 `close()` 보장

---

## 11. 기존 기능 회귀 테스트 결과 `[FACT]`

- 기존 PHASE 6.5~7-B 테스트 **63/63 전부 통과** (0 failures).
- `MeasurementEngine`, `TimestampGate`, `MeasurementResultWriter`, `BackgroundRenderer`, `ArCoreSessionManager`, READY 게이트, Reset, Save Gate, 기존 W/L/H·CBM 표시 로직 미변경 확인.
- 실기기에서의 ARCore 세션/카메라/Depth 동시 동작 회귀 확인은 `[DEVICE TEST REQUIRED]`.

---

## 12. APK 정보 `[FACT]`

| 항목 | 값 |
|---|---|
| 빌드 명령 | `./gradlew :app:assembleDebug` — **BUILD SUCCESSFUL** |
| 배포 경로 | `apk-output/OnNodeDepthPoC-PHASE8A-debug.apk` |
| 파일 크기 | `143,087,243` bytes (~136.5 MB) |
| SHA-256 | `6815D63C012EC518D58A8A4E9A3728C4DE7E49ADBF46F7B5FF2C232871F4BC2E` |
| applicationId | `com.onnode.depthpoc` |
| versionCode | `5` |
| versionName | `0.9.0-phase8a` |

---

## 13. 실제 기기 검증 필요 항목 `[DEVICE TEST REQUIRED]`

1. Galaxy 실기기에서 `OpenCVLoader.initLocal()` 로드 성공 및 `backend=OPENCV` 동작 확인
2. `Frame.acquireCameraImage()` 호출 시 기존 ARCore 카메라 렌더링/Depth 획득 FPS 저하 여부 및 `ResourceExhaustedException` 미발생 확인
3. 실제 택배 박스(단색·무늬·테이프 포함) 대상 4개 꼭짓점 Overlay가 실제 박스 모서리 위치와 회전/스케일 정합되는지 육안 확인
4. 조명 변화·배경 복잡한 환경에서의 오검출/미검출 빈도 및 `processingTimeMs` 실측
5. Session Reset / Tracking LOST 시 Overlay 즉시 소거 및 기존 Depth 측정(W/L/H, CBM, Save) 무영향 확인

---

## 14. 알려진 한계와 다음 단계 제안

### 알려진 한계
- **2D 단일 면 한정**: 현재는 박스 한 면의 4개 2D 꼭짓점만 인식하며, 3D 좌표·Depth 융합·W/L/H 계산에는 연결되지 않음 `[FACT]`.
- **배경/조명 의존성**: 박스 색상이 바닥/배경과 매우 유사하거나 강한 그림자가 경계를 끊는 경우 Canny 기반 검출이 실패할 수 있음 `[NOT VERIFIED]`.
- **APK 용량 증가**: OpenCV 멀티-ABI 포함으로 APK가 ~136.5 MB로 증가 (추후 `arm64-v8a` ABI 필터 또는 App Bundle로 경량화 가능) `[FACT]`.
- **단위 테스트 백엔드 차이**: JVM 테스트는 Pure-Kotlin 백엔드를 검증하며, OpenCV native C++ 백엔드 자체의 런타임 실행은 실기기 검증 필요 `[DEVICE TEST REQUIRED]`.

### 다음 단계 제안 (PHASE 8-B 이후)
1. Galaxy 실기기에서 PHASE 8-A APK 설치 후 OpenCV 백엔드 동작, 좌표 정렬, 처리 시간 검증
2. 실기기 피드백 반영 후, 검증된 2D 4꼭짓점과 ARCore Depth/Pose를 결합하는 독립 3D 프로토타입 설계 (기존 READY 게이트와 분리 검증)
