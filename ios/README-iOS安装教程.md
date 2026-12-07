# AlphaDesk iOS 原生版（免费 Apple ID 自签安装指南）

`AlphaDesk iOS` 采用苹果原生 **SwiftUI** 编写（纯只读安全架构，零第三方依赖，出门在外无需开电脑即可通过 5G/Wi-Fi 直接扫描全链 Alpha 永续合约起爆甜区、作战卡、BSC `0x73d8` 站内总仓与一键生成 1h 战报唤起手机 X 发推）。

在**没有 \$99/年 付费开发者账号**的情况下，推荐以下两种 **0 成本免费安装方式**（任选其一）：

---

## 方法一：免装 30GB Xcode，直接用云端打好的 `.ipa` 30秒装进 iPhone（最省心推荐！）

GitHub Actions 云端每次发版都会自动用 Xcode 编译好 **`AlphaDesk-iOS-Sideload.ipa`** 并挂载在仓库 [Releases](https://github.com/bigbabyfxx-a11y/AlphaDesk/releases) 页面。由于你电脑目前尚未安装体积庞大的完整版 Xcode，用免费签名工具直接装 `.ipa` 最快：

1. 在 Mac 下载免费的 **Sideloadly**（官网 `https://sideloadly.io/`，仅约 40MB；或使用 **AltStore**，支持在同一 Wi-Fi 下自动续期 7 天证书，免插线！）。
2. 从本仓库 Releases 下载 **`AlphaDesk-iOS-Sideload.ipa`**。
3. 用数据线将 iPhone 连上 Mac（首次连接点“信任此电脑”），把 `.ipa` 拖进 Sideloadly 窗口，输入你的普通免费 Apple ID 账号，点击 **Start** 即可自动完成个人免费签名并安装到手机桌面！
4. **首次在 iPhone 打开前做两步开启**：
   - iPhone `设置 -> 通用 -> VPN与设备管理` -> 点击你的 Apple ID -> 点击 **信任**；
   - iPhone `设置 -> 隐私与安全性 -> 滑到最底部「开发者模式」` -> 开启并重启确认一次即可正常打开。

---

## 方法二：使用 Xcode 打开源码工程连手机编译安装

如果你后续从 Mac App Store 安装了完整版 **Xcode**：

1. 双击打开工程文件：`ios/AlphaDeskIOS/AlphaDeskIOS.xcodeproj`
2. 在 Xcode 左侧点击最顶部的蓝色图标 **`AlphaDeskIOS`** -> 右侧切换到 **`Signing & Capabilities`**：
   - 勾选 **`Automatically manage signing`**
   - 在 **`Team`** 下拉框点击 `Add an Account...`，登录你的普通免费 Apple ID 并选中 `你的名字 (Personal Team)`
   - 在 **`Bundle Identifier`** 一栏把 `com.mingma.alphadesk.ios` 后面随便改几个属于你自己的字母（免费证书要求全局唯一 ID，如 `com.你的名字.alphadesk`）
3. 用数据线连接 iPhone，在 Xcode 顶部设备栏选中你的 iPhone，点击左上角 **`▶`（Run）** 按钮，编译完成后自动装入手机！
