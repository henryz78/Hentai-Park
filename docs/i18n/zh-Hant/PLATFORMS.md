# 平台與安裝

HentaiPark 最初只為 Android 手機開發。**目前唯一推薦日常使用的是 Android 手機版。** 只有手機版的介面配置和操作體驗經過實機測試與反覆微調。Android 平板和其他各端都還在原型驗證階段。

<a id="android"></a>

## Android 手機

Android 7.0 以上可安裝 APK，多數手機選 `arm64-v8a`。

## Android 平板

與手機共用 APK，依裝置架構選擇即可。平板的大螢幕配置和操作方式仍在驗證中。

<a id="ios"></a>

## iPhone

需要 iOS 15 或以上版本。安裝前必須簽署 IPA；標示 `unsigned` 的檔案需要重新簽署。能否安裝取決於描述檔。覆蓋更新時請沿用原有的 Bundle ID 與簽署身分，以保留資料與鑰匙圈存取權。無法在 App 內直接安裝更新。

iOS 可能暫停背景下載、錄製及翻譯，長時間任務請保持前景。訂閱檢查由系統排程，強制結束 App 後可能停止。離線 HLS 保留播放清單與分段。HTML 遊戲需 iOS 17 以上才能隔離存檔，相容的 Flash 遊戲可嘗試使用站點提供的同源 Ruffle 播放器，尚未實機驗證；跨來源框架可能收不到虛擬按鍵。App 鎖會遮蔽切換器預覽；無法全面阻擋截圖、用音量鍵翻頁或手動選擇更新率。部分站點驗證無法在 iOS 完成，播放與下載取決於系統支援的格式。

### 安裝步驟（側載）

在電腦上從 [Sideloadly 官網](https://sideloadly.io/) 安裝簽署工具。Windows 使用者還需要桌面版 iTunes 和 iCloud。如已安裝 Microsoft Store 版，請先解除安裝，再使用官網 Windows 下載區提供的 Apple 連結安裝這兩個元件。

使用簽名工具前，請確認其來自官網或可信來源；下面的免費 Apple ID 簽名步驟會要求輸入 Apple ID 和密碼。

1. 從發布頁下載檔案名稱含 `unsigned` 的 IPA 到電腦。
2. 用傳輸線連接 iPhone，並在手機上選擇信任這台電腦。
3. 開啟 Sideloadly，選擇 IPA 檔案，填入 Apple ID（建議使用電子郵件形式的 Apple ID），點擊 Start 並依提示輸入密碼，等待安裝完成。
4. 在 iPhone 的「設定 → 一般 → VPN 與裝置管理」（舊版系統為「描述檔與裝置管理」）中信任對應的開發者憑證。
5. 若系統為 iOS 16 以上，在「設定 → 隱私權與安全性 → 開發者模式」中開啟開發者模式，並依提示重新啟動後確認。

免費 Apple ID 簽名的 App 通常 7 天後失效，需要重新用相同 Apple ID 簽名安裝；覆蓋安裝應保持相同的簽署身分以保留資料。部分站點需要可存取原站的網路環境。

其他安裝方式：

- [TrollStore](https://github.com/opa334/TrollStore)：僅適用於其支援的系統版本。可在手機下載 IPA 後透過「分享 → TrollStore」安裝，無需續簽。
- 付費憑證或 Apple 開發者帳號：可使用 Feather、輕鬆簽（ESign）等工具在手機上使用憑證簽名安裝，可用時間取決於憑證有效期。請只使用可信來源的工具。

## iPad

iPadOS 15 以上可試用，與 iPhone 共用 IPA。簽署方式、背景工作與媒體格式限制見 [iPhone 一節](#ios)。

## macOS

macOS 12 及以上可試用通用 ZIP，支援 Apple 晶片與 Intel。體驗套件採用臨時簽署，尚未通過 Apple 公證。

應用程式使用鑰匙圈中的 `com.hentaipark.hentaiPark.site-storage` 金鑰保護站台登入狀態。更新臨時簽署的應用程式後，macOS 可能再次要求授權。確認應用程式來源可信後，可在系統提示中選擇「永遠允許」。請勿刪除此項目，否則可能無法讀取原有的加密資料。

## Windows

Windows 提供 x64 與 ARM64 安裝程式及可攜式 ZIP。 可攜版 ZIP 解壓縮後即可執行。標示 `unsigned` 的檔案未經簽署。Windows 備份包含閱讀標註、酒館資源及對話。站點登入狀態可選，還原後請核對原文位置與對話，保留原始檔案。用戶端需要系統裝有 Microsoft Edge WebView2，缺少時所有站點都無法載入，視窗下方會提示原因並提供下載按鈕。

## Linux

GTK 預覽版可瀏覽、閱讀與下載，使用 GStreamer 播放及 WebKitGTK 登入。僅驗證過 Ubuntu 26.04 x86_64 本機建置的 `.deb`，其他發行版、架構與完整桌面功能仍待驗證。見[建置與限制](../../linux/DEVELOPMENT.md)。

## Web

可[自行架設](../../../clients/web/DEPLOYMENT.md)，每個執行個體供一人使用，遠端存取需要執行個體的登入憑證，建議使用 HTTPS，可信任的私人網路也可透過 HTTP 直連。各平台不會自動同步。 Web 支援 JSON 和 `.parkbak`。與 Android 交換 .parkbak 時可移轉收藏、進度、歷史、標註、訂閱目標、酒館資源和會話、共用設定及選取的站點憑證。請核對報告中的平台專用項目。匯入後請核對收藏與進度，並另外保存已下載的媒體。

<a id="updates"></a>

## 應用程式與外掛更新

可在「設定 → 關於」檢查軟體更新，在站點管理審閱外掛更新。啟動檢查可關閉。Android 和 Linux 將驗證後的安裝包交給系統。Windows 會開啟安裝程式，或更新可寫入的可攜版並重新啟動，保留 `data`。iPhone 和 iPad 可分享或匯出 IPA 後重新簽署安裝。macOS 安裝於 `/Applications/HentaiPark.app` 時可開啟未簽署的 PKG，其他位置或系統阻擋安裝時可用 ZIP。Web 設定[主機升級工作](../../../clients/web/DEPLOYMENT.md#从-web-请求-docker-升级)後可要求升級，否則由管理員更新。
