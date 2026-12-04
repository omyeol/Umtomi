# Umtomi 인수인계

Codex와 Antigravity에서 같은 폴더를 열어 순서대로 작업한다.

`E:\DEV\CODEX\Umtomi`

새 세션에서는 **“`AGENTS.md`와 `HANDOFF_KO.md`를 읽고 지금 작업 폴더에서 이어서 작업해줘.”**라고 시작하면 된다. 작업을 넘기기 전에 저장되지 않은 편집을 저장하고, 아래 작업 상태와 검증 결과를 갱신한다.

## 현재 상태

- **Android 5.15.8 (빌드 108) & iOS 5.4.11 (빌드 13) 멀티탭 리더 오작동·로딩 멈춤 수정 및 현재 페이지 전후 윈도우 로딩 적용·공개 릴리스 완료 (커밋 `2f4248e`, 피드 `eb29bfe`).**
  - **iOS (`umtomi/ios/Umtomi/HitomiService.swift`, `AppStore.swift`, `Views.swift`, `UmtomiTests/ReaderWindowTests.swift`, `project.yml`)**:
    - 무제한 디코딩 비트맵 누수(`retainedImageCache`) 제거, `imageCache` 비용을 실제 디코딩 비트맵 크기(`bytesPerRow * height`, 120MB/40장)로 제한 및 메모리 경고 시 즉시 정리, `imageDataCache` 96MB/400건 제한, `URLSession` 타임아웃(25s/45s)·호스트당 최대 연결 6개 설정.
    - `HitomiImageTaskCache`를 참조 카운트 + `withTaskCancellationHandler` 기반으로 전면 교체하여 탭 전환/스크롤 시 대기 중인 호출과 마지막 대기자 이탈 시 하위 네트워크 요청을 즉시 취소.
    - 전체 페이지 일괄 프리페치 대신 현재 보고 있는 페이지 기준 전후 윈도우(`AppStore.readerWindowOrder`, 기본 `-4 ~ +8`, 최대 동시 3개, 유지 범위 `-6 ~ +12` 바깥 `UIImageView.image` 해제)로 전환하고, 페이지드 모드도 인접 `±2` 페이지만 마운트·`-3 ~ +6` 윈도우만 프리페치.
    - `ZoomableVerticalReaderScrollView`에 `dismantleUIView` 정리와 `isRestoringScrollPosition`·세대(`generation`) 가드를 추가해 탭 전환 시 스크롤 위치가 0페이지로 덮어쓰이던 버그 수정, `RemoteImageView`·`ensureReaderTabLoaded`의 `CancellationError`/`URLError.cancelled` 오판 수정, 만료된 `gg.js` URL 자동 갱신(`refreshReaderTabURLIfNeeded`) 및 실패 페이지 탭 재시도(`↻`) 추가.
    - GitHub Actions([#47339814668](https://github.com/omyeol/Umtomi/actions/runs/47339814668)) `success`, `E:\DEV\CODEX\Umtomi\artifacts\Umtomi-iOS-5.4.11.ipa` (`3,503,222` bytes, SHA-256 `7453bf0901417ac044362a624e8e938ed443dc39e050a0b1f88d024e991c31aa`, `Info.plist`: `xyz.sabok.umtomi` / `5.4.11` / `13`), 릴리스 `https://github.com/omyeol/Umtomi/releases/tag/ios-v5.4.11` 및 `livecontainer.json` 공개 검증 완료.
  - **Android (`umtomi/app/src/main/java/xyz/sabok/umtomi/util/LastReadPages.kt`, `services/DownloadService.kt`, `ui/ReaderActivity.kt`, `adapters/ReaderAdapter.kt`, `test/.../PortParityTest.kt`, `app/build.gradle.kts`)**:
    - `LastReadPages.readerWindowOrder` 및 `DownloadService.loadWindow` 추가: 오프라인 다운로드가 아닌 일반 리더 탭은 현재 페이지 전후 `-4 ~ +8`만 순차 로딩하고, 윈도우 밖 요청 및 비활성 임시 탭 요청은 즉시 취소(명시적 오프라인 다운로드는 기존대로 전체 다운로드 유지).
    - OkHttp 재시도 인터셉터에서 취소된 요청의 10회 반복 루프와 미종료 응답 누수 수정, `ReaderAdapter`에서 이미 캐시된 페이지 즉시 표시.
    - `.\umtomi\Build-Android.ps1 -Test` 통과 (`assembleDebug`, `testDebugUnitTest` 8개 스위트 25건 실패/오류/스킵 0, `lintDebug`). `E:\DEV\CODEX\Umtomi\artifacts\Umtomi-v5.15.8.apk` 및 `C:\Users\peopl\OneDrive\DEV\APK\Umtomi-v5.15.8.apk` (`21,559,864` bytes, SHA-256 `f331d74eefd958641cf61fecb2f0219e49b1162b5566d23af5f81eb9125bedec`). 릴리스 `https://github.com/omyeol/Umtomi/releases/tag/v5.15.8` (`latest`, 비인증 공개 API 검증 완료).
- **이전 5.15.7 / 5.4.10 (커밋 `1137915`, 피드 `b6ec2ef`)**: 새 3D 그라디언트 `U` 앱 아이콘 전 플랫폼 교체 (`Umtomi-v5.15.7.apk`, `ios-v5.4.10`).
- **이전 5.15.6 / 5.4.9 (커밋 `8f76ef9`)**: 공용 동기화 폴더·계정별 분리·동시 동기화 잠금(`sync.lock`/`sync-lease.json`)·iOS 고속 병렬 동기화 반영 완료 (`Umtomi-v5.15.6.apk`, `ios-v5.4.9`).
- **다음 작업.** 실기기 iOS(5.4.11) 및 Android(5.15.8)에서 작품 5개 이상을 동시에 열고 탭 전환·빠른 스크롤·장시간 대기 후 페이지 로딩 멈춤이 재발하지 않는지 확인한다. 또한 새 앱 아이콘 렌더링, iOS 생체인증 잠금 해제·OLED 다크모드·공용 폴더 병렬 동기화, Android 실기기 생체 인증·Google Drive 실계정 동기화·인앱 업데이터(`v5.15.8`)를 최종 확인한다.

## Android 빌드와 확인

저장소 루트에서 실행한다. 빌드 스크립트는 OneDrive 바깥에 중간 파일을 만들고, 프로젝트 `artifacts`와 사용자 APK 폴더에 결과를 복사한 뒤 해시를 비교한다.

```powershell
git status --short --branch
& .\umtomi\Build-Android.ps1 -Test
adb devices -l
```

- MuMu DEV가 실행 중이면 기기 주소 `127.0.0.1:16416`을 확인하고, 설치와 테스트 명령에서 `adb -s 127.0.0.1:16416`으로 기기를 지정한다.
- 기존 설치에 업데이트할 때는 패키지 `xyz.sabok.umtomi`와 이전 APK 서명을 확인한다. 최신 정식 빌드는 `C:\Users\peopl\OneDrive\DEV\APK\Umtomi-v5.15.8.apk`에 있다.
- 책장 저장소나 동기화 동작을 수정하기 전에 [저장소 계약](BOOKSHELF_STORAGE_CONTRACT.md)과 [Omyaru Browser 인수인계](<C:/Users/peopl/OneDrive/DEV/CODEX/BROWSER/docs/AI_HANDOFF.md>)를 확인한다.
- iOS 빌드 경로는 `.github/workflows/ios-ipa.yml`에 있다. 이전 작업, 릴리스 식별자, 해시는 [상세 작업 이력](CODEX_HANDOFF.md)에 기록되어 있다.

## 다음 전환 때 갱신할 항목

| 항목 | 기록할 내용 |
| --- | --- |
| 변경 | 버전, 수정한 경로, 핵심 동작 |
| 검증 | 실행한 검사, 사용 기기, 확인한 동작 |
| 산출물 | APK 또는 IPA 경로, 배포 여부 |
| 다음 작업 | 미완료 항목, 재현 조건, 관련 파일 |
