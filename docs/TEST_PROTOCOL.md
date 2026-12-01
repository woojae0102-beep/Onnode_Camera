# Test Protocol — Markerless Dual Platform Depth

마커(ArUco / QR / AprilTag) **부착 금지**. 일반 골판지 박스만 사용.

Depth 획득 성공 ≠ L/W/H 성공. 이번 단계에서는 L/W/H·CBM을 제품 데이터로 저장하지 않는다.

## 공통 조건

- 동일 박스, 가능한 한 동일 조명/거리
- `marker_attached = false` 고정
- 결과는 `shared/measurement_contract.json` 준수 JSON으로 저장
- 상태: PASS / PARTIAL / FAIL / NOT TESTED

## TEST A — 정지 촬영

1. 박스 정면 / 측면 / 상단
2. 카메라 정지
3. Depth 갱신 여부, tracking, valid_pixel_ratio 기록

## TEST B — 핸드헬드

1. 정면 시작 → 좌우 → 측면 → 상단
2. Tracking 유지 / 연속 Depth 획득 여부

## TEST C — 거리

- 약 0.5 m / 1.0 m / 1.5 m (실측 거리 기록)

## TEST D — 표면

- 일반 골판지
- 무늬 거의 없음
- 테이프
- 어두운 표면
- 조명 변화

## TEST E — 장시간 안정성

- 연속 촬영
- Depth 오류 / Tracking Loss
- 발열 / FPS / 메모리 (기기에서 관찰 기록)

## 실행

| 플랫폼 | 방법 |
|---|---|
| Android | Android Studio → 실기기 Run → UI «결과 저장» |
| iOS | **macOS + Xcode** → 실기기 Run → UI «결과 저장» |

시뮬레이터 Depth 성공으로 보고하지 말 것.
