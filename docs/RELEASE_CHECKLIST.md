# Release checklist — Prime Minutes

每個版本發布前照這份清單逐項做完。每一步都附上實際執行的檔案或指令：
Android 在 `android` 分支、iOS 在 `ios` 分支，兩邊是獨立的樹，版本號要各自同步。
流程的原始出處是程式本身（`.github/workflows/release.yml`、`.github/workflows/ci.yml`、
`scripts/`、`ios/` 底下腳本與 `docs/TESTFLIGHT.zh-TW.md`），如果這份文件和那些檔案不一致，以檔案為準並回來修這份文件。
注意：所有 `ios/...` 路徑與 `docs/TESTFLIGHT.zh-TW.md` 都只存在於 `ios` 分支，不在 `android` 分支上；
在任何分支上都可以這樣讀它們：`git show origin/ios:docs/TESTFLIGHT.zh-TW.md`、`git show origin/ios:ios/App/Info.plist`。

## 1. 版本同步（先做，髒工作樹不要動）

- Android 改 `app/build.gradle.kts` 的 `versionName` 與 `versionCode`
  （例如 `0.58.2` 時 `versionCode` 必須比上一版大）。
- iOS 改 `ios/App/Info.plist` 的 `CFBundleShortVersionString`（版本號，必須與 Android 相同）與
  `CFBundleVersion`（build 號，必須比 TestFlight 上已上傳過的號碼大，同一個號碼不能重用，見
  `docs/TESTFLIGHT.zh-TW.md` 第五節）。提醒：`ios/App/Info.plist` 與 `docs/TESTFLIGHT.zh-TW.md`
  只存在於 `ios` 分支，`android` 分支上沒有 `ios/` 目錄；從 `android` 讀它們用
  `git show origin/ios:ios/App/Info.plist`（詳見第 6 節開頭的說明）。
- 這兩步做完之前不要 tag：`.github/workflows/release.yml` 有「Tag matches versionName」守衛，
  tag `v<版本>` 與 `versionName` 不一致會直接失敗；而且 tag 若不等於 `versionName`，
  App 每天檢查更新時會永遠看到「有新版」。

## 2. 凍結 RC commit

- 把要發布的那個 commit 確定下來（包含版本同步的 commit），之後不再往這個分支加新功能。
- 發布前先跑 `./gradlew testDebugUnitTest`（JVM 單元測試；CI 的 `.github/workflows/ci.yml`
  也只跑這一項加 instrumented suite 的編譯）：
  `./gradlew :app:testDebugUnitTest :app:compileDebugAndroidTestKotlin`。

## 3. 裝置驗證（RC commit 上執行，結果要留紀錄）

- Android：用 `scripts/test-on-device.sh [serial]` 跑 instrumented 測試套件。
  不要用 `./gradlew connectedAndroidTest`——它會先卸載正式版並刪掉使用者的會議紀錄與模型
  （腳本開頭有說明）。它用 `-PisolatedTestId` 裝成 `studio.primeminutes.androidtest`，
  與正式版並存。
- 發布前另外跑一次 launch smoke：`./gradlew assembleRelease -PreleaseSmoke`
  （真實 release 的 R8 規則、debug 簽名；見 `scripts/test-on-device.sh` 開頭說明）。
- 實機至少一台、發布前在真機上完整走一次錄音→逐字稿→摘要；iOS 則在 Mac 上跑測試後再裝到 iPhone 驗證，
  例如 `ios/tests/run.sh`（host 測試）與 `ios/uitests/run.zsh <TestName|all>`
  （真機 XCUITest，見該腳本開頭的 SEED／前置條件說明）。iOS 分支沒有 GitHub Actions CI，
  這兩個腳本是唯一的自動關卡；跳過的測試（XCTSkip）要在發布紀錄中寫明原因，不要當作通過默默帶過。
- 對照發行說明檢查：這版的已知問題（例如 issue #10、#11 的狀態）要實際去 GitHub 開頁面核對，
  沒有量測過的數字不要寫進發行說明。

## 4. release.yml dry run（在 tag 之前）

- 在 GitHub Actions 手動觸發 `.github/workflows/release.yml` 的 `workflow_dispatch`
  （或 `gh workflow run release.yml --ref android`）：這個模式只建置 APK 並上傳為 artifact，
  不建立 Release。它會依序跑 JVM 單元測試、建置 release APK（有設定 keystore secrets 時）
  與 `scripts/room-ctor-check.sh`（檢查 Room 資料庫建構子有沒有被 R8 拿掉）。
- dry run 綠燈、artifact 能下載，才進下一步。

## 5. Tag 與 GitHub Release（Android）

- 在 RC commit 上打 tag：`git tag v<versionName>` 後 push（例如 `git push origin v0.58.2`）。
- tag push 會觸發 `release.yml` 的正式模式：先檢查 tag 與 `app/build.gradle.kts` 的 `versionName`
  一致，再建置簽名 APK、產生 `primeminutes-v<版本>.apk` 與 `.sha256`，並建立 GitHub Release。
- workflow 的 Release 內文只有一行固定文字，所以正式文字要事後補：
  `gh release edit v<版本> --notes-file <檔案>`
  內容用依這版建立的 `docs/release-notes-v<版本>.md`，並確認
  `CHANGELOG.md` 已在同一個 PR 補上這版的條目（最好在 tag 之前就完成，不要事後補）。

## 6. TestFlight（iOS，在 Mac 上）

> 注意：本節的所有 iOS 步驟與路徑（`ios/...`、`docs/TESTFLIGHT.zh-TW.md`）都活在 `ios` 分支，不在 `android` 分支上。
> 在任何分支上都可以這樣讀取它們，不需要切換分支：`git show origin/ios:docs/TESTFLIGHT.zh-TW.md`、
> `git show origin/ios:ios/App/Info.plist`、`git show origin/ios:ios/tests/run.sh`。

- 依 `docs/TESTFLIGHT.zh-TW.md` 第二節：Xcode → Window → Organizer → 選最新那筆 PrimeMinutes 封存
  → Distribute App → App Store Connect → Upload（Automatically manage signing）。
- 上傳後在 App Store Connect 的 TestFlight 分頁等建置版本處理完成，沒有回答出口合規的問題
  （Info.plist 已宣告只用 HTTPS 標準加密），再把建置版本加入內部或外部測試群組（同一文件第三、四節）。

## 7. 收尾

- 在 `CHANGELOG.md` 把 `[<版本>]` 那一節的日期補上（發布當天），與 GitHub Release 同步。
- 清理已合併的分支：發布用的暫存分支與已 merged 的 PR 分支在確認不再需要後刪除，
  避免下次從錯的 ref 建置（刪除前先 `git branch --merged origin/android` 之類指令核對）。
- 下一個版本的開發從 `android`／`ios` 分支繼續；版本號在下次發布前照第 1 步才改，不要提前改。
