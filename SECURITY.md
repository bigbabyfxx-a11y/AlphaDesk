# Security & Privacy Policy (安全与隐私说明)

## 1. 零私钥 / 零 API Key 只读运行模式（默认推荐）
AlphaDesk 的全部核心行情与链上分析功能——包括 **全链永续合约异动排行**、**BSC 市场监控**、**`0x73d8` 币安 Alpha 总仓净流向穿透**、**外部大户/Dev 减持对比** 以及 **只读守护钱包**——均默认采用**纯只读公开接口与公共 RPC 节点**运行，**无需导入任何私钥，也无需填写币安 API Key**。

## 2. 本机系统级凭据隔离（可选交易模式）
仅当你主动使用 BSC 链上 DEX 交易或付费 Etherscan 前 100 持仓接口时，客户端才会将私钥、自定义 RPC 节点或 API Key 存储在**当前操作系统的原生加密凭据库**中：
- **macOS**：通过 `keychain-helper.swift` 以 `stdin/stdout` 管道（绝不经过命令行参数 `argv`）写入系统 **macOS Keychain（钥匙串）**。
- **Windows**：通过系统内置 **Windows DPAPI (`ProtectedData` · `CurrentUser` 作用域)** 以隐藏管道加密保存至 `%LOCALAPPDATA%\AlphaDesk\vault\`，绑定当前 Windows 登录账户，跨用户或拷贝文件均无法解密。
- **Linux / 其他**：使用随机主盐派生的 `PBKDF2-HMAC-SHA256` + `AES-256-GCM` 加密保存并限制 `0600` 权限。

## 3. 无遥测与最小第三方依赖
- 客户端**不包含任何后台统计、遥测或第三方云端服务器**，仅直接请求公开行情/风控接口（Binance Public API、DEX Screener、GoPlus Security）及用户配置的 BSC RPC 节点。
- Java 生产构建仅依赖开源 `org.web3j:core`，全部源码公开可审计。

## 4. 风险提示
链上代币及永续合约波动剧烈，内置潜力评分、轧空信号及 GoPlus 安全检测仅供量化研究与辅助参考，不构成任何投资建议。启用真实链上交易前请务必控制每日额度并核验合约风险。
