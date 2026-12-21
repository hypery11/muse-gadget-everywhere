# Muse Gadget Everywhere

**把手邊的 Android 變成 Meta 個人助理 Muse 的新裝置。** 抽屜裡的平板、換下來的手機、客廳的電視：裝一個 App，和 Muse 配對，它就有了新工作。不需要 root，免費，開放原始碼。

[![Release](https://img.shields.io/github/v/release/hypery11/muse-gadget-everywhere?include_prereleases&color=6eb4ff)](https://github.com/hypery11/muse-gadget-everywhere/releases)
[![Android](https://img.shields.io/badge/Android-7.0%2B-6eb4ff)](docs/COMPATIBILITY.md)
[![License](https://img.shields.io/github/license/hypery11/muse-gadget-everywhere)](LICENSE)

[**下載**](#下載與安裝) · [English](README.md) · [完整功能（英文）](docs/FEATURES.md) · [討論區](https://github.com/hypery11/muse-gadget-everywhere/discussions)

![平板在七點響鈴、顯示有按鈕的提醒，並在 Muse 來電時響起](docs/img/hero-zh-TW.gif)

## 它能做什麼

| | |
| --- | --- |
| **叫你起床** | 鬧鐘和計時器直接在裝置上響，沒有網路也行。Muse 可以幫你設定。 |
| **顯示重要的事** | 有文字、圖片和按鈕的卡片。平常則是待機畫面：時間、下一個鬧鐘、Muse 最新的卡片。 |
| **Muse 打來就響** | 先看到 Muse 為什麼打來，再決定接聽或拒絕。你接聽之前，麥克風不會打開。 |
| **聽得到「Hey Muse」** | 說一聲就開始語音通話。實驗功能，要自己開啟。 |
| **說話、播放、看** | 語音和視訊通話、聊天、影音、Cast、朗讀、拍照，以及在裝置上辨識文字和條碼。 |
| **連上你的家** | 在固定時間或事件後執行的場景、Home Assistant 和 MQTT。對外的動作要你允許才會執行。 |

能做到哪些，依裝置的硬體和你給的權限而定。[所有功能與限制（英文）→](docs/FEATURES.md)

| 書桌上 | 手上 | 客廳裡 |
| :-: | :-: | :-: |
| ![平板的待機畫面：時間、下一個鬧鐘和卡片](docs/img/tablet-zh-TW.jpg) | ![手機上有按鈕的提醒](docs/img/phone-zh-TW.jpg) | ![電視顯示 Muse 來電](docs/img/tv-zh-TW.jpg) |

*畫面取自真實 App（0.5.0-beta.5）在模擬器上的執行結果，文字為示範內容，外框是畫的。App 介面目前是英文。*

## 下載與安裝

| | 大多數裝置，含 Chromecast | 使用 16 KiB 記憶體頁面的裝置 |
| --- | --- | --- |
| **0.5.0-beta.5**：本頁的全部功能 | [**Universal APK**](https://github.com/hypery11/muse-gadget-everywhere/releases/download/v0.5.0-beta.5/muse-gadget-0.5.0-beta.5-universal-debug.apk) | [Modern APK](https://github.com/hypery11/muse-gadget-everywhere/releases/download/v0.5.0-beta.5/muse-gadget-0.5.0-beta.5-modern-debug.apk) |
| **0.3.1**：最新穩定版，沒有通話、聊天、鬧鐘、待機畫面和 Hey Muse | [Universal APK](https://github.com/hypery11/muse-gadget-everywhere/releases/download/v0.3.1/muse-gadget-0.3.1-universal-debug.apk) | [Modern APK](https://github.com/hypery11/muse-gadget-everywhere/releases/download/v0.3.1/muse-gadget-0.3.1-modern-debug.apk) |

1. **安裝。** 手機或平板：下載 APK，打開並允許安裝。電視：[使用 ADB](docs/GETTING_STARTED.md#install)。需要 Android 7.0 以上。
2. **先不用 Muse 試試看。** 開啟 App → **Start service → Try a card → Show card**。這一步不需要帳號。
3. **配對。** 從 [gadgets.muse.ai](https://gadgets.muse.ai/settings/sdk-tokens) 取得 token，在 App 選 **Pair with Muse**。再到手機的 Muse App → Settings → Devices → Add Device。[配對說明（英文）→](docs/GETTING_STARTED.md#connect-muse)
4. **開口問它。** 出現 **Connected to your Muse** 後，跟 Muse 說：「在我的平板上顯示歡迎訊息。」

想讓 Muse 在你用其他 App 時也能打開畫面，請到 **Device → Diagnostics & setup → Grant overlay** 允許。

<details>
<summary>開始之前：Muse 帳號、更新與簽章</summary>

- Muse 需要帳號、手機 App 和 SDK token，並受 [Muse SDK 條款](https://gadgets.muse.ai/sdk-terms)規範。能不能和 Muse 通話也依帳號而定。配對需要裝置支援以藍牙低功耗廣播。
- 更新會保留配對與設定：直接把新的 APK 裝上去。0.2 之後公開的版本都用同一把開發簽章，正式簽章仍在規劃。[更新方式（英文）](docs/GETTING_STARTED.md#install)
- 還在用 0.2 或 0.3.0？請更新。這兩版信任一個已經出問題的根憑證。[詳情](CHANGELOG.md)
- 檢查碼在[版本頁面](https://github.com/hypery11/muse-gadget-everywhere/releases)。

</details>

**在你的裝置上能用，或是不能用？[告訴我們](https://github.com/hypery11/muse-gadget-everywhere/issues/new?template=device_report.yml)。** 每一份回報都能幫到下一個用同款裝置的人。

## 用它來開發

Kotlin 負責 Android 硬體與生命週期，Python 負責檢查指令、場景與整合；未修改的 [Muse Gadget SDK](https://github.com/meta/muse-gadget-sdk) 負責配對與連線。Muse、App 裡的按鈕和你的場景用的是同一套指令，你也可以[加入自己的指令](docs/FEATURES.md#workspace-diagnostics-and-trusted-developer-mode)。

```sh
git clone --recurse-submodules https://github.com/hypery11/muse-gadget-everywhere.git
cd muse-gadget-everywhere
./gradlew :app:assembleDebug
```

需要 JDK 17、Android SDK 35、NDK 28.2.13676358、CMake、Python 3.11，以及 PATH 上 3.9 以上的 python3。請從[架構](docs/ARCHITECTURE.md)、[建置指南](docs/BUILD.md)與[第一個貢獻](CONTRIBUTING.md)開始。

<details>
<summary>與 Muse Linux gadget SDK 的功能對照</summary>

本 App 與上游 Muse Linux gadget SDK 的對照。打勾代表 0.5.0-beta.1 已驗證；較新的項目會標明是哪個測試版新增的。

| 功能 | 狀態 | 需求 |
| --- | --- | --- |
| 下次連線時把當機報告傳給 Muse | ✓ | |
| 健康檢查與 `device.diagnose`（含代理設定） | ✓ | |
| 與 Muse 對話：文字、照片、聊天紀錄與檔案上傳 | ✓ | 已配對的 Muse |
| Android 分享目標 | ✓ | |
| 自動化廣播（`SEND_TO_MUSE`） | ✓ | 在設定中開啟 |
| 上游格式的自訂指令 | ✓（僅主機端測試） | 開發者模式 |
| Muse 可建立的 Android 自訂指令（`commands.list`、`commands.put`、`commands.delete`） | ✓ | |
| 語音通話與語音備忘 | 0.5.0-beta.2 新增 | 麥克風；沒有麥克風的電視可接 USB 或有線耳機麥克風。尚不支援藍牙耳機 |
| 即時顯示 Muse 正在寫的回覆 | 0.5.0-beta.2 新增 | 已配對的 Muse |
| 遙控器麥克風 | 評估中 | 麥克風可正常收音的遙控器；若遙控器的麥克風無法使用，可改接 USB 或有線耳機麥克風，目前不作承諾 |
| 喚醒詞：說「Hey Muse」就開始語音通話 | 0.5.0-beta.3 新增，實驗性功能 | 麥克風。另外需要一項權限，讓你看得到它正在聆聽：手機和平板是通知，電視是「顯示在其他應用程式上層」 |
| 視訊通話：一邊說話，一邊看到 Muse 的畫面 | 0.5.0-beta.3 新增 | 麥克風；不需要相機 |
| 在裝置上響的鬧鐘和計時器 | 0.5.0-beta.5 新增 | 電視要允許「顯示在其他應用程式上層」才看得到畫面 |
| 待機畫面，也可當螢幕保護程式 | 0.5.0-beta.5 新增 | |
| Muse 來電：裝置響鈴，由你接聽 | 0.5.0-beta.5 新增 | 麥克風；電視另需「顯示在其他應用程式上層」 |

喚醒詞預設關閉，要自己開啟。歡迎[告訴我們它聽不聽得懂你說的「Hey Muse」](https://github.com/hypery11/muse-gadget-everywhere/issues/new?template=device_report.yml)。[Hey Muse 和視訊通話的用法（英文）](docs/FEATURES.md#voice-and-video-calls)。

裝置宣告有麥克風，或接上 USB 或有線耳機麥克風時，才會提供語音功能；否則 App 會顯示一行說明，表示需要麥克風。Linux 專屬的部分（系統服務、安裝程式、帳號隔離）不在本 App 的範圍內。

</details>

## 驗證範圍

目前主要實機是 **Chromecast with Google TV（Android 14、32 位元使用者空間）**。已驗證 Muse 雲端指令、BLE 配對、Cast 播放控制、朗讀、卡片與重開機重連。另有 API 24／35 與 16 KiB ARM64 模擬器驗證。

實體手機／平板、真實 Home Assistant／MQTT 環境與 72 小時長時間測試仍需要補充。原生加密依賴的已知安全公告仍開放追蹤，詳見[安全邊界](docs/SECURITY.md)。

[相容性](docs/COMPATIBILITY.md) · [驗證摘要](docs/VALIDATION-RESULTS.md) · [重現測試](docs/VALIDATION.md) · [回報你的裝置](https://github.com/hypery11/muse-gadget-everywhere/issues/new?template=device_report.yml)

## 一起讓它更好

回報裝置、改善安裝步驟、翻譯文件，或在[討論區](https://github.com/hypery11/muse-gadget-everywhere/discussions)分享場景，英文或繁體中文都歡迎。想寫程式請看 [CONTRIBUTING](CONTRIBUTING.md)。

如果你的舊平板有了新工作，給一顆 ⭐，讓更多人找得到這個專案。

## 授權

[Apache-2.0](LICENSE)。這是獨立的社群專案，與 Meta 無關，也未獲其背書。Muse 為其所有人的商標。
