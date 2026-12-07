import Foundation

/**
 * BSC On-Chain Binance Alpha 2.0 Custody (0x73d8) & GoPlus Real Whale Chip Inspector for iOS.
 */
actor BSCChipEngine {
    static let shared = BSCChipEngine()

    static let binanceAlphaCustody = "0x73d8bd54f7cf5fab43fe4ef40a62d390644946db"
    private let publicBscRpc = "https://bsc-dataseed-public.bnbchain.org"

    private let knownEntities: [String: String] = [
        "0x73d8bd54f7cf5fab43fe4ef40a62d390644946db": "币安Alpha总仓",
        "0x238a358808379702088667322f80ac48bad5e6c4": "PancakeV4金库",
        "0x28e2ea090877bf75740558f6bfb36a5ffee9e9df": "UniswapV4池管",
        "0x543714f349970cd3b02d6dc6a85ac8641f2bb3a3": "Alpha跨币做市商",
        "0xf89d7b9c864f589bbf53a82105107622b35eaa40": "Bybit热钱包",
        "0x0d0707963952f2fba59dd06f2b425ace40b492fe": "Gate热钱包",
        "0x53f78a071d04224b8e254e243fffc6d9f2f3fa23": "KuCoin热钱包",
        "0x4982085c9e2f89f2ecb8131eca71afad896e89cb": "MEXC热钱包",
        "0x8894e0a0c962cb723c1976a4421c95949be2d4e3": "币安热钱包6",
        "0x28c6c06298d514db089934071355e5743bf21d60": "币安热钱包14",
        "0x000000000000000000000000000000000000dead": "黑洞销毁",
        "0x0000000000000000000000000000000000000000": "零地址销毁"
    ]

    private let excludedFromRealWhale: Set<String> = [
        "0x73d8bd54f7cf5fab43fe4ef40a62d390644946db",
        "0x238a358808379702088667322f80ac48bad5e6c4",
        "0x28e2ea090877bf75740558f6bfb36a5ffee9e9df",
        "0xf89d7b9c864f589bbf53a82105107622b35eaa40",
        "0x0d0707963952f2fba59dd06f2b425ace40b492fe",
        "0x53f78a071d04224b8e254e243fffc6d9f2f3fa23",
        "0x4982085c9e2f89f2ecb8131eca71afad896e89cb",
        "0x8894e0a0c962cb723c1976a4421c95949be2d4e3",
        "0x28c6c06298d514db089934071355e5743bf21d60",
        "0x000000000000000000000000000000000000dead",
        "0x0000000000000000000000000000000000000000",
        "0x0000000000000000000000000000000000000001"
    ]

    /**
     * Reads live block-accurate 0x73d8 Binance Alpha Custody % via BSC eth_call.
     */
    func queryLiveAlphaCustodyPercent(contract: String) async -> Double? {
        let token = contract.lowercased()
        guard token.hasPrefix("0x") && token.count == 42 else { return nil }
        let balData = "0x70a08231000000000000000000000000" + String(Self.binanceAlphaCustody.dropFirst(2))
        let supData = "0x18160ddd"

        async let balHexOpt = ethCall(to: token, data: balData)
        async let supHexOpt = ethCall(to: token, data: supData)
        let (balHex, supHex) = await (balHexOpt, supHexOpt)
        guard let bStr = balHex, let sStr = supHex,
              let bal = hexToDouble(bStr), let sup = hexToDouble(sStr), sup > 0 else {
            return nil
        }
        return min(100.0, max(0.0, 100.0 * bal / sup))
    }

    func inspectToken(
        contract: String,
        fallbackSymbol: String = "",
        fallbackName: String = "",
        priceUsd: Double = 0,
        change24h: Double = 0
    ) async throws -> BSCChipSummary {
        let addr = contract.lowercased()
        async let liveCustodyOpt = queryLiveAlphaCustodyPercent(contract: addr)
        async let goplusRaw = fetchGoPlus(contract: addr)

        let (liveCustody, gp) = try await (liveCustodyOpt, goplusRaw)
        let sym  = !fallbackSymbol.isEmpty ? fallbackSymbol : (gp["token_symbol"] as? String ?? Fmt.shortAddr(addr))
        let name = !fallbackName.isEmpty ? fallbackName : (gp["token_name"] as? String ?? sym)
        let hCount = Int(Double(gp["holder_count"] as? String ?? "0") ?? 0)
        let creatorPct = (Double(gp["creator_percent"] as? String ?? "0") ?? 0) * 100.0
        let buyTax  = (Double(gp["buy_tax"] as? String ?? "0") ?? 0) * 100.0
        let sellTax = (Double(gp["sell_tax"] as? String ?? "0") ?? 0) * 100.0
        let honeypot = (gp["is_honeypot"] as? String) == "1"
        let mintable = (gp["is_mintable"] as? String) == "1"

        var holderItems: [HolderItem] = []
        var realTop10 = 0.0
        var gpAlphaPct = 0.0

        if let rawHolders = gp["holders"] as? [[String: Any]] {
            for h in rawHolders {
                let ha = (h["address"] as? String ?? "").lowercased()
                guard ha.hasPrefix("0x") else { continue }
                let pct = (Double(h["percent"] as? String ?? "0") ?? 0) * 100.0
                let apiTag = (h["tag"] as? String ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
                let isLocked = (h["is_locked"] as? Int == 1) || (h["is_locked"] as? String == "1")
                let isContract = (h["is_contract"] as? Int == 1) || (h["is_contract"] as? String == "1")

                if ha == Self.binanceAlphaCustody { gpAlphaPct = pct }
                let entity = knownEntities[ha] ?? (!apiTag.isEmpty ? apiTag : (isLocked ? "锁仓合约" : (isContract ? "合约池/金库" : "")))
                let isPoolOrCustody = excludedFromRealWhale.contains(ha)
                    || isLocked
                    || apiTag.lowercased().contains("pancake")
                    || apiTag.lowercased().contains("uniswap")
                    || apiTag.lowercased().contains("null")
                    || apiTag.lowercased().contains("burn")

                if !isPoolOrCustody {
                    realTop10 += pct
                }
                holderItems.append(HolderItem(address: ha, percent: pct, entityLabel: entity, isExcludedCustodyOrPool: isPoolOrCustody))
            }
        }

        let finalAlphaPct = liveCustody ?? gpAlphaPct
        let prevKey = "alphadesk.custody.\(addr)"
        let hasPrev = UserDefaults.standard.object(forKey: prevKey) != nil
        let prevVal = UserDefaults.standard.double(forKey: prevKey)
        let delta = hasPrev ? (finalAlphaPct - prevVal) : 0.0
        UserDefaults.standard.set(finalAlphaPct, forKey: prevKey)

        return BSCChipSummary(
            symbol: sym,
            name: name,
            contractAddress: addr,
            priceUsd: priceUsd,
            change24h: change24h,
            holderCount: hCount,
            binanceAlphaPercent: finalAlphaPct,
            binanceAlphaDelta: delta,
            realWhaleTop10Percent: realTop10,
            creatorPercent: creatorPct,
            buyTaxPercent: buyTax,
            sellTaxPercent: sellTax,
            isHoneypot: honeypot,
            isMintable: mintable,
            holders: holderItems,
            updatedAt: Date()
        )
    }

    private func fetchGoPlus(contract: String) async throws -> [String: Any] {
        let urlStr = "https://api.gopluslabs.io/api/v1/token_security/56?contract_addresses=\(contract)"
        guard let url = URL(string: urlStr) else { throw URLError(.badURL) }
        var req = URLRequest(url: url, timeoutInterval: 15)
        req.setValue("application/json", forHTTPHeaderField: "Accept")
        let (data, _) = try await URLSession.shared.data(for: req)
        guard let root = try JSONSerialization.jsonObject(with: data) as? [String: Any],
              let res = root["result"] as? [String: Any],
              let info = res[contract] as? [String: Any] else {
            return [:]
        }
        return info
    }

    private func ethCall(to: String, data: String) async -> String? {
        guard let url = URL(string: publicBscRpc) else { return nil }
        var req = URLRequest(url: url, timeoutInterval: 10)
        req.httpMethod = "POST"
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        let payload: [String: Any] = [
            "jsonrpc": "2.0",
            "id": 1,
            "method": "eth_call",
            "params": [["to": to, "data": data], "latest"]
        ]
        req.httpBody = try? JSONSerialization.data(withJSONObject: payload)
        guard let (respData, _) = try? await URLSession.shared.data(for: req),
              let json = try? JSONSerialization.jsonObject(with: respData) as? [String: Any],
              let hex = json["result"] as? String else {
            return nil
        }
        return hex
    }

    private func hexToDouble(_ hex: String) -> Double? {
        let clean = hex.hasPrefix("0x") ? String(hex.dropFirst(2)) : hex
        let trimmed = clean.drop(while: { $0 == "0" })
        if trimmed.isEmpty { return 0.0 }
        var acc = 0.0
        for ch in trimmed {
            guard let digit = Int(String(ch), radix: 16) else { return nil }
            acc = acc * 16.0 + Double(digit)
        }
        return acc
    }
}
