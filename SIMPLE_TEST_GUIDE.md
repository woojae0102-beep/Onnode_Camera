# OnNode Depth PoC — 쉬운 테스트 안내 (갤럭시)

이 문서는 **개발자가 아닌 분**도 갤럭시 스마트폰에서 ARCore Depth 테스트를 할 수 있도록 작성했습니다.

목표: **APK 파일 하나**를 만들어 폰에 설치하고, Depth가 **실제로** 나오는지 확인합니다.  
(가로·세로·높이 L/W/H 자동 측정은 이 단계에서 하지 않습니다.)

---

## 전체 흐름 (3단계)

1. PC에서 APK 만들기 → `build_apk.bat` 더블클릭  
2. 갤럭시에 APK 설치  
3. 앱 실행 후 화면의 **「Depth 데이터: 획득 성공」** 확인

---

## 1. PC에 한 번만 설치할 것

현재 이 프로젝트 PC에는 Android 빌드 도구가 **없을 수 있습니다.**  
아래가 없으면 APK가 만들어지지 않습니다.

### 필수 (Studio GUI 없이 빌드)

1. **JDK 17** (필수 — Studio 동봉 Java 25는 이 프로젝트에서 빌드 실패)
   ```bat
   winget install --id Microsoft.OpenJDK.17 -e
   ```
2. **Android SDK** (Platform 35 + Platform-Tools)  
   - 이미 `%LOCALAPPDATA%\Android\Sdk`에 있으면 재사용  
   - 없으면 Android Studio를 **설치만** 하고 SDK를 받은 뒤, 이후 빌드는 `build_apk.bat`만 사용하면 됩니다 (GUI Run 불필요)

기본 SDK 위치 예:

`C:\Users\본인계정\AppData\Local\Android\Sdk`

---

## 2. APK 만들기 (가장 단순한 방법)

1. 탐색기에서 폴더를 엽니다.

`C:\Users\YHE\Desktop\OnNode_Dual_Platform_Depth_PoC`

2. **`build_apk.bat`** 파일을 **더블클릭**합니다.  
3. 검은 창(명령 프롬프트)이 열립니다.  
   - 처음에는 다운로드 때문에 **수 분** 걸릴 수 있습니다.  
4. 성공하면 창에 다음과 비슷하게 표시됩니다.

```text
[성공] APK 생성 완료
파일: ...\OnNode_Dual_Platform_Depth_PoC\apk-output\OnNodeDepthPoC-debug.apk
```

5. 실패하면 `[실패]`와 함께 **부족한 설치 항목**이 한글로 안내됩니다. 안내대로 설치한 뒤 다시 실행하세요.

### APK 파일 위치

```text
C:\Users\YHE\Desktop\OnNode_Dual_Platform_Depth_PoC\apk-output\OnNodeDepthPoC-debug.apk
```

Android Studio에서 Run 버튼을 누를 필요는 **없습니다.**

---

## 3. 갤럭시에 설치하기

### 준비

- ARCore / Depth를 지원하는 갤럭시(또는 다른 Android) 권장  
- Depth를 못 쓰는 폰에서는 앱은 열려도 **「Depth 데이터: 미획득」**만 나옵니다 → **성공이 아닙니다**  
- Play 스토어에서 **Google Play 서비스 for AR**(또는 ARCore)를 설치·업데이트

### 설치 방법 A — USB로 복사

1. USB로 폰을 PC에 연결  
2. `apk-output\OnNodeDepthPoC-debug.apk`를 폰 다운로드 폴더 등으로 복사  
3. 폰 **내 파일**(또는 삼성 **내 파일**) 앱에서 해당 APK를 탭  
4. **설치**  
5. 「알 수 없는 앱 설치」/「이 출처 허용」이 뜨면 **허용** 후 다시 설치

### 설치 방법 B — 카카오톡·드라이브·메일

APK를 본인에게 보내고 폰에서 열어 설치합니다. (동일하게 출처 허용 필요할 수 있음)

### 설치 방법 C — ADB (선택, PC에 SDK가 있을 때)

```bat
"%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe" install -r "C:\Users\YHE\Desktop\OnNode_Dual_Platform_Depth_PoC\apk-output\OnNodeDepthPoC-debug.apk"
```

---

## 4. 앱에서 Depth 테스트하기

1. 앱 이름: **OnNode Depth PoC**  
2. 카메라 권한 → **허용**  
3. 실내에서 **무늬가 있는 바닥·벽**을 비추며 천천히 움직입니다.  
4. 아래 화면 문구를 확인합니다.

| 화면 표시 | 의미 |
|---|---|
| **ARCore 지원: 지원** | 이 폰에서 ARCore 사용 가능 |
| **Depth API 지원: 지원** | Depth AUTOMATIC 사용 가능 |
| **Tracking 상태: 정상 (TRACKING)** | 카메라 추적 정상 |
| **Depth 데이터: 획득 성공 (가로x세로…)** | **실제 Depth 이미지 획득 — 여기까지가 성공** |
| 화면 위 색 지도(Heatmap) | 가까움=파랑, 멈=빨강 |
| **Depth 데이터: 미획득 — 성공 아님** | Depth 없음 → **실패/미성공** |

5. **결과 저장** 버튼을 누르면 JSON 파일이 폰에 저장됩니다.  
   - Depth를 못 받은 상태로 저장해도 파일은 생기지만, 토스트에 **「Depth 미획득 — 성공 아님」**이라고 뜹니다.

저장 위치 예:

`Android/data/com.onnode.depthpoc/files/test-results/`

---

## 5. 성공 / 실패 판정 (중요)

| 상황 | 판정 |
|---|---|
| APK 설치만 됨 | 설치 성공일 뿐, Depth 테스트 성공 **아님** |
| 앱이 열림 | 실행 성공일 뿐, Depth 성공 **아님** |
| `Depth 데이터: 획득 성공` + Heatmap 표시 | **Depth 테스트 성공** |
| `Depth API 지원: 미지원` 또는 `미획득` | **성공 아님** |

L/W/H(박스 치수)는 이 PoC에서 **계산하지 않습니다.**

---

## 6. 자주 묻는 문제

**Q. build_apk.bat이 바로 실패합니다.**  
A. Android Studio + SDK Platform 35가 없습니다. 위 1절을 먼저 완료하세요.

**Q. 설치가 차단됩니다.**  
A. 설정 → 보안/앱 → 해당 파일 앱의 **알 수 없는 앱 설치** 허용.

**Q. Depth만 안 됩니다.**  
A. 기기가 Depth 미지원이거나, 조명이 너무 어둡거나, 흰 벽만 비추면 tracking/depth가 약합니다. Play Services for AR도 확인하세요.

**Q. Android Studio를 자세히 다룰 줄 모릅니다.**  
A. Studio는 **설치와 SDK 받기**만 하면 됩니다. APK는 `build_apk.bat`으로 만듭니다.

---

## 7. 최종 보고 (이 PC 실측, 2026-11-30)

| 항목 | 결과 |
|---|---|
| 1. APK 생성 **가능** 여부 | **가능** (Studio GUI 없이 `build_apk.bat`) |
| 2. APK **실제** 생성 여부 | **예** — `BUILD SUCCESSFUL` |
| 3. APK 파일 경로 | `C:\Users\YHE\Desktop\OnNode_Dual_Platform_Depth_PoC\apk-output\OnNodeDepthPoC-debug.apk` |
| APK 크기 | 7,267,957 bytes (~6.9 MB) |
| 사용 JDK | Microsoft OpenJDK 17.0.21 (`C:\Program Files\Microsoft\jdk-17.0.21.103-hotspot`) |
| 4. 갤럭시 설치 방법 | 위 3절 (APK 복사 후 설치 / 선택적 adb) |
| 5. Depth 테스트 방법 | 위 4–5절 |
| 6. 실기기에서 아직 확인 못 한 것 | ARCore 지원, Depth API 지원, Tracking, Depth 실제 획득, Heatmap, JSON 저장 실측 |

> 참고: Android Studio에 포함된 JBR(Java 25)로는 Gradle/Kotlin이 실패했습니다.  
> JDK 17을 쓰면 Studio GUI를 열지 않고도 APK를 만들 수 있습니다.

Depth 획득은 **갤럭시에서 앱을 실행해야만** 확인할 수 있습니다.
