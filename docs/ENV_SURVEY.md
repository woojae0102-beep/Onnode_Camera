# Environment Survey — PHASE 2 Host

조사 일시: 2026-11-25 (Windows host)

## Windows

| 항목 | 결과 |
|---|---|
| OS | Microsoft Windows NT 10.0.19045.0 |
| Android Studio | **미설치** (Program Files / LocalAppData / winget 검색 결과 없음) |
| JDK / JBR | **PATH 없음**, JAVA_HOME 미설정 |
| Android SDK | `%LOCALAPPDATA%\Android\Sdk` **없음** |
| platform-tools / ADB | **없음** |
| Gradle (global) | **없음** |
| Kotlin (global) | **없음** |
| USB 디버깅 기기 식별 | ADB 부재로 **불가** |

## iOS / macOS

| 항목 | 결과 |
|---|---|
| Host | Windows — **macOS 아님** |
| Xcode | **없음** (`xcodebuild` 없음) |
| Swift | 호스트에서 확인 불가 |
| iOS SDK | 없음 |
| Apple Developer 서명 | 본 호스트에서 수행 불가 |
| iPhone 실기기 연결 빌드 | **불가** |

## 대안 (승인 전 외부 유료 서비스 미사용)

1. Android Studio + JDK 17 + SDK 설치 후 Android 실기기 검증
2. 사용 가능한 Mac에서 `ios/OnNodeDepthPoC.xcodeproj` 빌드
3. 접근 가능한 macOS CI (사용자 승인 후)

## 결론

- **소스/문서/공통 규격**: 본 PoC에 구현 가능·완료
- **실기기 Depth 검증**: 현재 호스트에서는 Android/iOS 모두 **NOT TESTED**
- Windows만으로 iOS 네이티브 빌드 성공을 주장하지 않음
