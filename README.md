<p align="center">
  <img src="docs/screenshots/app-icon.png" width="96" alt="Prime Minutes" />
</p>

<h1 align="center">Prime Minutes</h1>

<p align="center">
  <b>錄下會議，手機自己整理出誰說了什麼、決定了什麼。</b><br>
  逐字稿與主題摘要全部在手機上離線完成，不用帳號，不上傳。
</p>

<p align="center">
  <a href="https://github.com/vieenrose/PrimeMinutes/releases/latest"><img alt="Android" src="https://img.shields.io/github/v/release/vieenrose/PrimeMinutes?sort=semver&label=Android&logo=android&logoColor=white&color=3DDC84"></a>
  <a href="https://testflight.apple.com/join/saH9YxEA"><img alt="iOS" src="https://img.shields.io/badge/iOS-TestFlight-000000?logo=apple&logoColor=white"></a>
  <img alt="授權" src="https://img.shields.io/badge/license-GPL--3.0-blue">
  <a href="https://vieenrose.github.io/PrimeMinutes/slides/PrimeMinutes-zh-TW.html"><img alt="簡報" src="https://img.shields.io/badge/簡報-線上預覽-0A7A52"></a>
</p>

<p align="center"><img src="docs/screenshots/demo-studio.gif" width="300" alt="功能導覽"><br>
<sub>iPhone 實機導覽：場次庫與合集 → 點摘要裡的時間看原話（跟著播放）→ 逐字稿 → 只問這個合集，回答附出處 → 處理佇列（<a href="docs/screenshots/demo-studio.mp4">MP4</a>）</sub></p>

## 下載安裝

| | 怎麼裝 | 需求 | 掃碼 |
|---|---|---|:---:|
| **Android** | 到 [Releases](https://github.com/vieenrose/PrimeMinutes/releases/latest) 下載 APK，App 每天會自動檢查新版 | Android 8.0 以上、約 2019 年後的處理器（ARMv8.2）；摘要與提問需 RAM 8 GB 以上 | <img src="docs/screenshots/qr-android.png" width="100" alt="Android 下載 QR code"> |
| **iPhone** | 先裝 TestFlight，再開啟[公開測試連結](https://testflight.apple.com/join/saH9YxEA)，後續由 TestFlight 更新 | iOS 17.0 以上；RAM 4 GB 以上（摘要與提問需 6 GB 以上） | <img src="docs/screenshots/qr-ios.png" width="100" alt="iOS TestFlight QR code"> |

第一次使用需下載語音模型和摘要模型（下載前也能先錄音）；可設定只用 Wi‑Fi。摘要模型是 [Prime6 v2 RC2](https://huggingface.co/Luigi/Prime6-2GB-meeting-summarizer-zh-LiteRT/tree/main/v2-rc2)（約 3.7 GB），也是目前唯一的摘要與提問模型，只在 Android RAM 8 GB 以上、iPhone RAM 6 GB 以上的機型提供；記憶體未達門檻的機型照樣轉錄，只是沒有摘要和提問。「向會議提問」直接使用 Prime6 v2 RC2，不再另外下載第二個語言模型（全庫提問另需約 164 MB 的語意搜尋模型）。

RAM 4 GB 以上的機型（iOS 17 以上）：

| | 機型 |
|---|---|
| **iPhone（4 GB，只轉錄、無摘要與提問）** | XS、XS Max、11、11 Pro、11 Pro Max、12 mini、12、13 mini、13、SE（第 3 代） |
| **iPhone（6 GB，含摘要與提問）** | 12 Pro、12 Pro Max、13 Pro、13 Pro Max、14、14 Plus、14 Pro、14 Pro Max、15、15 Plus |
| **iPhone（8 GB 以上，含摘要與提問，最順）** | 15 Pro、15 Pro Max、16、16 Plus、16 Pro、16 Pro Max、16e、17、17 Pro、17 Pro Max、17e、Air |

實機測試過 iPhone 13（4 GB，只轉錄、無摘要與提問）、iPhone 14 Pro Max 與 iPhone 17e；其他機型依記憶體容量列出，XS、XS Max 的晶片（A12）較慢。3 GB 機型（如 iPhone XR、SE 第 2 代）無法執行。

## 能做什麼

| 邊錄邊出字 | 一氣呵成主題摘要 | 摘要點了就聽原話 |
|:---:|:---:|:---:|
| <img src="docs/screenshots/qs-capture.png" width="220" alt="錄音"> | <img src="docs/screenshots/10-summary.png" width="220" alt="主題摘要"> | <img src="docs/guide/70-citation-preview.png" width="220" alt="摘要：點時間看原話預覽"> |
| **搜尋和提問** | **認得說話的人** | **逐字稿隨手修正** |
| <img src="docs/screenshots/meeting-search-ask.gif" width="220" alt="搜尋與提問"> | <img src="docs/screenshots/people-voice-suggestion.png" width="220" alt="辨識聲音建議名字"> | <img src="docs/screenshots/11-transcript.png" width="220" alt="逐字稿"> |

- **邊錄邊出字**：說完話大約兩秒，文字就上螢幕，還標好是誰說的。
- **一鍵開始錄音**：對 Siri 說「用 Prime Minutes 錄音」，或用控制中心、鎖定畫面、動作按鈕、主畫面小工具，直接打開錄音室開錄。
- **沒下載模型也能錄**：先錄下來，模型下載好再轉錄。
- **錄音中找字和提醒**：即時逐字稿可以搜尋；設定名字或關鍵字，有人提到就提醒（在手機上比對）。
- **主題摘要與精簡標題**：錄音時就在背景開始閱讀逐字稿，停下後由 Prime6 v2 RC2 讀完剩餘內容（過長時分段整理），寫出附 `[m:ss]` 出處的主題摘要與 26 字以內的標題。
- **摘要點了就聽原話**：每個時間點都能直接播放，播放器上方同時跳出那幾句原話，對照原本怎麼說；文字、說話者、換人位置都能修正，也能復原。
- **標記重點和聽重點**：錄音中按「標記重點」；播放時可以跳過靜音、點一位說話者讓其他人變淡。
- **搜尋和提問**：用意思找遍所有會議，直接問問題，回答會附上出處（提問的記憶體需求同摘要）。
- **合集**：同一個專案的會議收進一個合集（例如「尾牙籌備」），可以只針對這幾場提問；相似的會議，App 會主動問要不要建成合集。
- **認得說話的人**：名字用手機聯絡人，跨會議通用；開啟「辨識聲音」後，下次開會會建議名字（選用）。
- **匯入和分享**：匯入音訊、影片、雲端硬碟的檔案或 Podcast；分享成 PDF、Word，或整場會議 `.pmin`，Android 和 iPhone 互相打得開。在其他 App 按分享，也能把音訊、影片或 `.pmin` 送進 Prime Minutes（下次打開 App 時匯入）。
- **背景處理與即時動態**：錄音狀態顯示在鎖定畫面（支援的機型也顯示在動態島），停下後接著顯示這場的處理進度。切到背景時，iOS 26 以上會繼續處理佇列並顯示系統進度；較舊版本等系統安排的背景時段，或下次打開時接著做。

## 隱私與離線

- 錄音、逐字稿、摘要和聲音資料都只存在你的手機，所有模型都在手機上跑。
- 只有下載模型和使用 Podcast（搜尋節目、檢查新集數、下載單集和封面）會連網；不登入帳號，也不上傳雲端。
- 「辨識聲音」預設關閉，聲音資料不會匯出或備份，隨時可以刪除。幫別人命名前請先取得同意。
- 匯入或分享的內容由你自己負責；Podcast 等線上內容請確認你有權轉錄，從這類來源分享時預設不附音訊。

## 已知限制

- 摘要有時和原話不完全一致，重要內容請點時間出處核對。
- 摘要模型目前只針對繁體中文會議訓練與測試；英文會議的摘要與標題可能會寫成中文或中英夾雜，簡體中文會議的摘要尚未測試（摘要的簡繁字形依 App 的語言設定）（[#11](https://github.com/vieenrose/PrimeMinutes/issues/11)）。
- 下一代摘要模型 Prime8 仍在開發中。

## 相關連結

- [使用指南](docs/USER_GUIDE.md)：每個畫面怎麼用、運作方式和已知限制
- [產品簡報](https://vieenrose.github.io/PrimeMinutes/slides/PrimeMinutes-zh-TW.html)
- [官網](https://vieenrose.github.io/PrimeMinutes/)
- [討論區](https://github.com/vieenrose/PrimeMinutes/discussions)
- [回報問題](https://github.com/vieenrose/PrimeMinutes/issues)

## 開發者

這個分支是 iPhone 版（SwiftUI）；Android 版在 [android 分支](https://github.com/vieenrose/PrimeMinutes/blob/android/README.md)。需要 macOS、Xcode（iOS 26 SDK）與 cmake：

```bash
bash ios/native/build_app.sh iphoneos arm64        # 原生引擎 + App bundle
xcodebuild -project "ios/Xcode/PrimeMinutes.xcodeproj" -scheme "PrimeMinutes" -configuration Release \
  -destination "id=<裝置>" DEVELOPMENT_TEAM=<ID> -allowProvisioningUpdates SKIP_NATIVE_BUILD=1 build
bash ios/tests/run.sh                               # 與 Android 黃金資料比對
python3 tools/uiparity/check.py                     # 介面字串與 Android 的對齊程度
```

也可以開啟 `ios/Xcode/PrimeMinutes.xcodeproj`，選好 Team 和 iPhone 直接 Run。更多見 [開發說明](docs/DEVELOPMENT.md)。

## 授權

App 以 [GPL-3.0-or-later](https://github.com/vieenrose/PrimeMinutes/blob/android/LICENSE) 授權；模型、資料與第三方元件各依其授權，完整清單見 [NOTICE](NOTICE)，App 內在「設定 › 關於 › 開放原始碼授權」。
