import Foundation
import Security

// Exchange the secret over stdin/stdout so it never appears in process arguments.
let action = CommandLine.arguments.dropFirst().first ?? ""
let service = CommandLine.arguments.count > 2 ? CommandLine.arguments[2] : "local.codex.alpha-bsc.wallet"
let isRpc = service == "local.codex.alpha-bsc.rpc"
let isApi = service == "local.codex.alpha-bsc.etherscan"
let isXAuth = service == "local.codex.alpha-bsc.xauth"
let isBark = service == "local.codex.alpha-bsc.bark"
guard isRpc || isApi || isXAuth || isBark || service == "local.codex.alpha-bsc.wallet" else { exit(1) }
let account = "bsc-mainnet"
let query: [String: Any] = [
    kSecClass as String: kSecClassGenericPassword,
    kSecAttrService as String: service,
    kSecAttrAccount as String: account
]

func fail(_ message: String) -> Never {
    FileHandle.standardError.write(Data(message.utf8))
    exit(1)
}

switch action {
case "save":
    let data = FileHandle.standardInput.readDataToEndOfFile()
    if isRpc {
        guard data.count > 8 && data.count < 4096,
              let url = String(data: data, encoding: .ascii),
              (url.hasPrefix("wss://") || url.hasPrefix("https://")),
              let parts = URLComponents(string: url), parts.host != nil
        else { fail("RPC 节点地址格式无效。") }
    } else if isApi {
        guard data.count >= 8 && data.count <= 256,
              let key = String(data: data, encoding: .ascii),
              key.utf8.allSatisfy({ ($0 >= 48 && $0 <= 57) || ($0 >= 65 && $0 <= 90) || ($0 >= 97 && $0 <= 122) || $0 == 45 || $0 == 95 })
        else { fail("Etherscan API Key 格式无效。") }
    } else if isXAuth {
        guard data.count >= 16 && data.count <= 2048,
              let txt = String(data: data, encoding: .ascii),
              txt.split(separator: "\t", omittingEmptySubsequences: false).count == 4
        else { fail("X (Twitter) API 凭据格式无效。") }
    } else if isBark {
        guard data.count >= 6 && data.count <= 2048,
              String(data: data, encoding: .ascii) != nil
        else { fail("Bark 推送地址或 Key 格式无效。") }
    } else {
        guard data.count == 64,
              let key = String(data: data, encoding: .ascii),
              key.utf8.allSatisfy({ ($0 >= 48 && $0 <= 57) || ($0 >= 65 && $0 <= 70) || ($0 >= 97 && $0 <= 102) })
        else { fail("私钥格式无效。") }
    }
    let update = SecItemUpdate(query as CFDictionary, [kSecValueData as String: data] as CFDictionary)
    if update == errSecItemNotFound {
        var insert = query
        insert[kSecValueData as String] = data
        let status = SecItemAdd(insert as CFDictionary, nil)
        guard status == errSecSuccess else { fail("钥匙串保存失败（状态 \(status)）。") }
    } else if update != errSecSuccess {
        fail("钥匙串更新失败（状态 \(update)）。")
    }
case "get":
    var request = query
    request[kSecReturnData as String] = true
    request[kSecMatchLimit as String] = kSecMatchLimitOne
    var result: CFTypeRef?
    let status = SecItemCopyMatching(request as CFDictionary, &result)
    if status == errSecItemNotFound { fail("钥匙串中没有钱包，请先导入私钥。") }
    guard status == errSecSuccess, let data = result as? Data, (isRpc || isApi || isXAuth || isBark || data.count == 64) else {
        fail("读取钥匙串失败（状态 \(status)）。")
    }
    FileHandle.standardOutput.write(data)
case "exists":
    let status = SecItemCopyMatching(query as CFDictionary, nil)
    if status == errSecSuccess { exit(0) }
    if status == errSecItemNotFound { exit(2) }
    fail("查询钥匙串失败（状态 \(status)）。")
case "delete":
    let status = SecItemDelete(query as CFDictionary)
    guard status == errSecSuccess || status == errSecItemNotFound else { fail("删除钥匙串钱包失败（状态 \(status)）。") }
default:
    fail("不支持的钥匙串操作。")
}
