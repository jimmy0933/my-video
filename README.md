# myVideo 📥

用 Google 搜尋、開啟影片網站，播放影片時按影片右上角的綠色按鈕就能下載的 Android App（Kotlin + Jetpack Compose）。
技術架構、儲存庫配置與發佈流程沿用 [myX（my-download）](https://github.com/jimmy0933/my-download)，兩個 App 可以同時安裝。

## 功能

- 首頁與網址列可直接輸入關鍵字用 Google 搜尋（可選「只找影片」），或輸入任何網址
- 多分頁瀏覽、瀏覽紀錄
- 書籤：按網址旁的圖示加入，並記住看到的位置，下次開啟就回到那裡；可搜尋、改名稱
- **擋廣告**（設定頁可開關，預設開啟）：約 9 萬個廣告與追蹤網域、廣告空白區塊、浮在網頁或影片上的廣告（可單獨關閉）、彈出視窗（其他網站的新視窗不會自動跳出，可按提示的「開啟」）；網站不能正常播放時，可從「⋮」選單讓該網站不擋廣告
- 長按連結可另開新頁、在背景開新頁或複製連結
- **影片右上角有下載按鈕，不必先播放**（需要播放才有網址的網站，會自動靜音啟動一下再暫停）：支援一般頁面、嵌入式播放器（跨網域 iframe）與網頁全螢幕
- 選擇畫質：顯示解析度、格式、長度與大小；同頁有多部影片時，依長度辨識正在播放的那一部
- 下載管理：背景下載（同時 2 部）、暫停、續傳、刪除
- 清單會突顯剛才播放的影片
- 下載紀錄：保留所有下載過的影片（刪除影片後仍在），可搜尋；再次下載同一部時會提示
- 內建播放器（操作同 my-player）：左右滑快轉、上下滑換片、兩側點兩下跳 10 秒、雙指縮放與移動畫面（放大時滑動操作不變）、記住播放位置、靜音（換片後仍維持）；設定可調進度條的粗細、位置、透明度與自動隱藏時間
- HLS／DASH 影像與聲音自動合併成可快轉的 MP4；聲音是 MP3 等 MP4 不收的格式時自動轉成 AAC，其他情況不重新編碼
- 播放不了時可「轉成相容的 MP4」（H.264＋AAC）
- 設定頁可查看、複製或清除 Log；Log 裡的影片名稱會遮蔽
- 可自選下載資料夾，預設 `Movies/MyVideo`
- 其他 App 分享網址到 myVideo 會直接開啟

## 支援範圍

| 可以下載 | 不支援 |
| --- | --- |
| MP4／WebM／MOV 檔案 | 加密 HLS（AES-128、SAMPLE-AES）、DRM |
| 未加密 HLS（M3U8），含獨立音軌、BYTERANGE、DISCONTINUITY | 直播、需要登入／付費的內容 |
| 未加密 DASH（MPD，MP4 編碼、單一 Period） | |
| YouTube 公開影片（透過內建 `yt-dlp`，僅 MP4 畫質與 M4A 純音訊；影音合併使用 Android 原生 `Remuxer`，不打包 FFmpeg） | |

不繞過登入、付費、DRM 或網站的存取限制。請只下載您有權保存的內容。YouTube 解析元件使用 [`youtubedl-android`](https://github.com/yausername/youtubedl-android)（GPL-3.0），可在設定頁一鍵更新 `yt-dlp`。

## 建置與發佈

JDK 17、Android SDK 35、Gradle 8.11.1；最低 Android 10（API 29）。

```bash
gradle :app:testDebugUnitTest :app:assembleDebug
```

推送 `main` 後，GitHub Actions 會測試、簽章、驗證 APK，並更新唯一的 [`latest` Release](../../releases/latest)。

簽章需要在 **Settings → Secrets and variables → Actions** 設定 `KEYSTORE_BASE64`、`KEYSTORE_PASSWORD`、
`KEY_ALIAS`、`KEY_PASSWORD`（可使用與 myX 相同的一組）。未設定時仍會發佈可安裝的 APK，但使用臨時金鑰，
之後更新必須先解除安裝。

廣告清單 `adhosts.bin` 由 [StevenBlack/hosts](https://github.com/StevenBlack/hosts)（MIT）產生，更新方式：
`python3 tools/update-ad-hosts.py`。

## 程式結構

| 檔案 | 用途 |
| --- | --- |
| `PageScript.kt` | 在每個 frame 觀察影片位置與串流來源，必要時靜音啟動播放器取得網址 |
| `AdBlock.kt` | 廣告網域比對、隱藏廣告區塊、阻擋彈出視窗 |
| `BrowserTab.kt` | WebView 分頁、攔截媒體請求與其標頭 |
| `MediaUrl.kt`、`Hls.kt`、`Dash.kt`、`Resolver.kt` | 辨識來源、解析播放清單、列出畫質 |
| `PlayerScreen.kt` | 內建播放器 |
| `Fetcher.kt`、`Remuxer.kt`、`Converter.kt`、`VideoSaver.kt`、`DownloadService.kt` | 續傳下載、合併 MP4、儲存 |
