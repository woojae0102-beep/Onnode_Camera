# Android — ARCore Depth PoC

Kotlin + ARCore Depth API. OnNode Logistics OS와 독립.

## 요구 사항

- Android Studio Ladybug+ 권장
- JDK 17
- Android SDK 35
- ARCore 지원 실기기 (Depth는 런타임 검사)
- Google Play Services for AR

## 비개발자용 (권장)

프로젝트 루트의 **`build_apk.bat`** 더블클릭 → `apk-output\OnNodeDepthPoC-debug.apk` 생성  
설치·테스트: 루트 **`SIMPLE_TEST_GUIDE.md`**

## 개발자용 — Android Studio

1. Android Studio에서 `android/` 폴더 Open
2. SDK 경로를 `local.properties`에 설정 (`local.properties.example` 참고) — `build_apk.bat`이 자동 생성 가능
3. Gradle Sync
4. USB 디버깅 기기 Run

## 동작

- ARCore 설치/지원 검사
- `isDepthModeSupported(AUTOMATIC)`일 때만 Depth Mode 활성
- `acquireDepthImage16Bits()` → mm DEPTH16, Image.close() 필수
- Depth heatmap overlay
- «결과 저장» → `measurement_contract` JSON

## 주의

- 본 Windows 호스트 조사 시점: Studio/SDK **미설치** → 여기서 APK 빌드 성공으로 보고하지 않음
- Depth 획득 ≠ L/W/H
