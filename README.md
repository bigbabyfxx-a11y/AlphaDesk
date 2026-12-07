# ◈ AlphaDesk

**全链币安 Alpha 永续合约异动排行 × BSC 站内筹码流向穿透终端（Windows · macOS · iOS）**

![Version](https://img.shields.io/badge/version-v5.4.0-108f6e)
![Platform](https://img.shields.io/badge/platform-Windows%20%7C%20macOS%20%7C%20iOS%20PWA%20%26%20Bark-blue)
![Java](https://img.shields.io/badge/Java-21%20Bundled-orange)
![License](https://img.shields.io/badge/license-MIT-lightgrey)

**AlphaDesk** 是一款零门槛、自包含运行时（免装 Java）的原生桌面量化监控终端，支持 **Windows 10/11 (x64)** 与 **macOS (Apple Silicon / Intel)**。默认**无需任何 API Key、无需导入私钥**即可实时扫描全链（Ethereum / Solana / BSC / Base / Arbitrum / Sui）已上线币安 U 本位永续合约的 Alpha 项目轧空异动，并深度穿透 BSC 链上币安 Alpha 官方托管总仓（`0x73d8`）、V4 单例金库与野生大户筹码流向。

---

## 核心功能亮点

### 1. 币安 Alpha 全链永续合约异动排行（`全链合约异动`）
- **全链自动映射与防撞库**：实时交叉匹配全链在线 Alpha 代币与币安 U 本位永续合约，自动换算 `1X` / `1000X` / `1000000X` 乘数，并通过期现价格比值校验（`0.58 ~ 1.55`）彻底剔除跨链同名假币。
- **多维衍生品核心因子穿透**：
  - **量能异动**：日线级真实 **`7日量比`**（如 `5.6x`）。
  - **资金费率与高频结算识别**：实时展示费率、期现基差（`Mark - Index %`），自动标注 **`4h / 2h / 1h` 高频费率结算**（轧空加速器）。
  - **多周期 OI 持仓脉冲**：同步追踪 **`1h / 4h / 24h OI 增幅`**、**`OI ÷ 流通市值%`** 控盘杠杆度与 **`OI ÷ 链上池子流动性`** 期现撬动倍数。
  - **主力 vs 散户多空背离**：对比币安大户持仓多空比（`Top Trader L/S`）与全网散户账户多空比（`Retail L/S`），锁定 **`大户多·散户空`** 逼空结构。
- **起爆甜区（`0~100` 潜力分）与防画门惩罚**：
  - 自动绘制彩色胶囊标签（`放量 X.Xx`、`OI飙升 +X%`、`极负费率轧空`、`大户多·散户空`、`4h高频结算`、`站内锁筹 X%`、`追高防画门`）及 `ADL` 自动减仓风险评级。
  - 对尚未过热（`-6% ~ +22%`）但量比/OI/负费率共振的标的置顶标记为 **起爆甜区**；对高位过热或 `1h OI` 掉头减仓的标的自动降权预警 **追高防画门**。
- **合约 × 链上全景作战卡**：双击任意合约行即可查看期现三价基差、价格×OI 四象限判定、链上联动指标，并一键跳转币安合约页、DEX Screener 或 BSC 筹码详情页。
- **自定义高分提醒参数 + Apple iOS `Bark` 锁屏推送 + 免签全屏手机看板（`v5.4.0` 全新）**：
  - 点击 **`🔔 自定义提醒 / 手机Bark推送`** 可自由配置：**最低潜力分**（如 `≥80` 分）、**阶段限制**（仅起爆甜区防画门）、**最低 7日量比 / 1h OI 增幅 / 最大 24h 防追高涨幅上限**、**极负费率轧空阈值**（如 `≤-0.25%`）以及**同币防刷屏冷却时间**（分数二次跳涨 `+6` 分自动突破冷却）。
  - 支持接入免费开源的 **Apple iOS `Bark` 原生推送**（支持 Time-Sensitive 专注模式穿透或 Critical 静音强制响铃），同时可将 BSC `0x73d8` 站内抢筹与大户异动同步推送到手机锁屏。
  - **免签名、永不过期的 iPhone 全屏手机看板（PWA）**：手机 Safari 打开 **[https://bigbabyfxx-a11y.github.io/AlphaDesk/](https://bigbabyfxx-a11y.github.io/AlphaDesk/)** ->「分享 -> 添加到主屏幕」，无需 Sideloadly 或开发者证书即可全屏看盘；**点击手机 Bark 锁屏通知横幅还会直接拉起看板并自动弹出该币的全景作战卡！**

### 2. 过去 1 小时智能总结 · X (Twitter) 自动发推（`1h总结 · 发推`）
- **智能整点筛选与防刷屏冷却**：每 1 小时（支持整点对齐触发）汇总全链 Alpha 永续合约起爆甜区（如潜力分 `≥75`、极负费率轧空、`1h OI` 激增）及过去 1h BSC 站内 `0x73d8` 抢筹/聪明钱共振；若行情平淡或 4 小时内同币未进一步加速则自动跳过，绝不刷垃圾推文。
- **自动渲染 `1200×675` 深色量化排行榜高清配图（PNG）**：纯本地矢量生成适配 X 16:9 黄金比例的深色量化战报大图，大幅提升推特信息流曝光率。
- **双模式无缝发布**：
  - **全自动无人值守模式**：填写 X 官方 API v2 密钥（OAuth 1.0a，加密存储于 macOS 钥匙串 / Windows DPAPI），自动上传高清配图并定时发布推文。
  - **免 API 半自动模式**：一键将 `1200×675` 高清配图写入系统剪贴板并自动唤起已登录浏览器的 `x.com/intent/tweet` 页面，`Cmd+V / Ctrl+V` 粘贴图片点 Post 即发。

### 3. BSC 币安站内总仓流向与真实筹码穿透（`持仓异动`）
- **区块级 `0x73d8` 站内净流向监控**：通过免费公共 RPC `eth_call` 实时读取 **`0x73d8...46db`（币安 Alpha 2.0 官方托管总仓）** 余额占比与增减，第一时间捕获 **`币安站内抢筹净流入`** 与 **`币安站内砸盘净流出`**。
- **内置 BSC 实体标签字典**：自动识别并剥离 `[币安Alpha总仓]`、`[PancakeV4金库]`（`0x238a...e6c4`）、`[UniswapV4池管]`（`0x28e2...e9df`）、`[Bybit/Gate/KuCoin/MEXC热钱包]` 与 `[Alpha跨币做市商]`（`0x5437...b3a3`），还原剔除交易所与池子后的真实 **`外部大户前10%`** 及 Dev 减持动态。
- **零私钥「只读守护钱包」**：仅输入公开 `0x` 地址即可自动监控持仓变动与所持代币链上池子抽水（回撤 `≥25%` 告警）。

### 4. 聪明钱与做市商批量追踪（`地址追踪`）
- 支持最多 20 个 BSC 地址 `eth_getLogs` Topic-OR 合并扫描（节点受限时自动降级共享收据缓存）、自定义中文备注、原生 BNB 买卖识别，以及 **`≥2` 个追踪地址 15 分钟内同向买入同一代币的「聪明钱共振买入」告警**。

### 5. 双向行情监控与可选 BSC 链上风控交易（`市场监控` / `交易与钱包`）
- 主表支持 **`换手率 (Vol/Liq)`**、**`流通率 (MC/FDV)`**、**`区间幅度`** 实时排序，兼具 `[跌幅门槛% ~ 最大跌幅%]` 防归零抄底区间与右侧 **`放量拉升%`** 预警。
- 链上交易默认关闭；开启前强制通过 GoPlus 蜜罐/买卖税核验（带税币自动禁用 V3 仅走 V2）、PancakeV4 单例金库池深兜底核验、往返损耗（`≤25%`）检查、回执实收结算、Revert 自动退回今日额度，并配备全界面红色 **`■ 紧急停止交易`** 熔断按钮。

---

## 下载与安装（免装 Java）

前往本仓库右侧 **[Releases](../../releases)** 页面下载对应系统安装包（均已内置精简 Java 21 运行时，开箱即用）：

| 操作系统 | 推荐下载文件 | 说明 |
| --- | --- | --- |
| **Windows 10 / 11 (64位)** | `AlphaDesk-v5.4.0-Windows-x64-Setup.exe` | 标准安装包（自动创建桌面快捷方式与开始菜单项） |
| **Windows 免安装绿色版** | `AlphaDesk-v5.4.0-Windows-x64-Portable.zip` | 解压后直接双击 `AlphaDesk\AlphaDesk.exe` 即可运行 |
| **macOS (Apple Silicon M1~M4)** | `AlphaDesk-v5.4.0-macOS-arm64.dmg` | 打开后将 `AlphaDesk` 拖入 `Applications` 即可 |
| **iPhone 免签永不过期全屏手机端 (推荐)** | **[https://bigbabyfxx-a11y.github.io/AlphaDesk/](https://bigbabyfxx-a11y.github.io/AlphaDesk/)** | iPhone Safari 打开 ->「分享 -> 添加到主屏幕」，配合 Bark 锁屏推送一触直达作战卡 |
| **iOS 原生自签包 (.ipa 备选)** | `AlphaDesk-iOS-Sideload.ipa` | 适合有 Xcode 或付费开发者证书的用户自签安装（见 [iOS安装教程](ios/README-iOS安装教程.md)） |

> **首次打开系统安全提示说明（开源未商业公证软件通用）**：
> - **macOS**：首次打开若提示“无法验证开发者”，请在访达（Finder）中**按住 Control 键点击应用 -> 选择「打开」**；或在终端执行一次：
>   ```bash
>   xattr -cr /Applications/AlphaDesk-v5.2.0.app
>   ```
> - **Windows**：首次运行安装程序若弹出蓝色 SmartScreen 提示，点击 **「更多信息 (More info)」->「仍要运行 (Run anyway)」** 即可。

---

## 从源码自行构建

环境要求：**JDK 21+** 与 **Maven 3.9+**。

### macOS 构建 `.app` 与 `.dmg`
```bash
chmod +x ./build-mac.sh
./build-mac.sh --dmg --zip
# 产物位于 target/dist/AlphaDesk-v5.2.0.app 与 target/dist/AlphaDesk-v5.2.0-macOS-arm64.dmg
```

### Windows 构建绿色版 `.zip` 与安装版 `Setup.exe`
在 PowerShell 中执行（若本机装有 WiX Toolset 3.x 会同时生成 `Setup.exe`）：
```powershell
.\build-win.ps1 -Installer
# 或直接双击运行 build-win.bat
# 产物位于 target\dist\AlphaDesk-v5.2.0-Windows-x64-Portable.zip (及 Setup.exe)
```

### GitHub Actions 自动双平台打包发版
本仓库已内置 [`.github/workflows/build-and-release.yml`](.github/workflows/build-and-release.yml)：
1. 每次推送到 `main` 分支，GitHub 云端会自动并行构建 **Windows x64** 与 **macOS arm64** 安装包并上传至 Actions Artifacts。
2. 推送版本标签（例如 `git tag v5.2.0 && git push origin v5.2.0`）或在 GitHub Actions 页面手动触发 `Build & Release` 并勾选 `Publish a GitHub Release`，即可**全自动创建 GitHub Release 并挂载 Win/Mac 全套安装包与 `SHA256SUMS.txt`**。

---

## 本地数据目录与隐私安全

- **用户本地配置与快照目录**：`~/Documents/BinanceAlphaBSC/`（Windows 下为 `C:\Users\<用户名>\Documents\BinanceAlphaBSC\`），存放自选合约、收藏列表、追踪地址备注及历史快照，不随软件更新丢失。
- **系统级加密凭据隔离**：macOS 使用原生 **Keychain（钥匙串）**，Windows 使用原生 **DPAPI (`ProtectedData` · `CurrentUser`)**，全程在本地进程间通过管道传递，无任何云端上传。详见 [SECURITY.md](SECURITY.md)。

## 开源协议

本项目基于 [MIT License](LICENSE) 开源。量化有风险，实盘需谨慎。
