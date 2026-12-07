import Foundation

/**
 * Native Swift async/await engine matching All-Chain Binance Alpha tokens against
 * Binance USD-M Perpetual Futures (zero API keys, zero CORS restrictions on iOS).
 */
actor AlphaFuturesEngine {
    static let shared = AlphaFuturesEngine()

    private let alphaListURL = "https://www.binance.com/bapi/defi/v1/public/wallet-direct/buw/wallet/cex/alpha/all/token/list"
    private let fapiBases = ["https://fapi.binance.com", "https://www.binance.com"]
    private var preferredBaseIndex = 0

    private struct FundingRule: Sendable {
        let intervalHours: Int
        let floorPercent: Double
    }

    private struct DeepMetrics: Sendable {
        let volRatio7d: Double?
        let oiUsd: Double?
        let oi1h: Double?
        let oi4h: Double?
        let oi24h: Double?
        let topLs: Double?
        let retailLs: Double?
        let fetchedAt: Date
    }

    private var perpSymbols: Set<String> = []
    private var exchangeInfoAt: Date = .distantPast
    private var fundingRules: [String: FundingRule] = [:]
    private var deepCache: [String: DeepMetrics] = [:]
    private var rotationCursor = 0
    private var rawAlphaTokensCache: [[String: Any]] = []

    func cachedAlphaTokens() -> [[String: Any]] {
        rawAlphaTokensCache
    }

    func refreshAll(onFastPhase: @MainActor @Sendable @escaping ([FuturesRow]) -> Void) async throws -> [FuturesRow] {
        try await ensureExchangeAndFundingInfo()

        async let alphaData = fetchJSON(url: alphaListURL, timeout: 20)
        async let premData  = fetchFapiJSON(path: "/fapi/v1/premiumIndex", timeout: 15)
        async let tickData  = fetchFapiJSON(path: "/fapi/v1/ticker/24hr", timeout: 15)

        let (alphaRaw, premRaw, tickRaw) = try await (alphaData, premData, tickData)
        guard let alphaDict = alphaRaw as? [String: Any],
              let alphaList = alphaDict["data"] as? [[String: Any]] else {
            throw URLError(.cannotParseResponse)
        }
        rawAlphaTokensCache = alphaList

        var premMap: [String: [String: Any]] = [:]
        if let list = premRaw as? [[String: Any]] {
            for item in list {
                if let sym = item["symbol"] as? String { premMap[sym] = item }
            }
        }
        var tickMap: [String: [String: Any]] = [:]
        if let list = tickRaw as? [[String: Any]] {
            for item in list {
                if let sym = item["symbol"] as? String { tickMap[sym] = item }
            }
        }

        var matchedTokens: [(token: [String: Any], perpSym: String, mult: Int)] = []
        var bestLiqByPerp: [String: Double] = [:]
        var indexByPerp: [String: Int] = [:]

        for t in alphaList {
            if boolVal(t["offline"]) || boolVal(t["fullyDelisted"]) || boolVal(t["stockState"]) { continue }
            let price = numVal(t["price"])
            guard price > 0 else { continue }
            let sym = strVal(t["symbol"]).uppercased()
            let cex = strVal(t["cexCoinName"]).uppercased()
            if sym.lowercased().hasSuffix("on") && strVal(t["name"]).lowercased().contains("ondo") { continue }

            guard let m = matchPerp(sym: sym, cex: cex, alphaPrice: price, premMap: premMap) else { continue }
            let liq = numVal(t["liquidity"])
            if let prevLiq = bestLiqByPerp[m.perp], prevLiq >= liq { continue }
            bestLiqByPerp[m.perp] = liq
            if let idx = indexByPerp[m.perp] {
                matchedTokens[idx] = (t, m.perp, m.mult)
            } else {
                indexByPerp[m.perp] = matchedTokens.count
                matchedTokens.append((t, m.perp, m.mult))
            }
        }

        var fastRows = matchedTokens.map { item in
            buildRow(token: item.token, perpSym: item.perpSym, mult: item.mult,
                     prem: premMap[item.perpSym], tick: tickMap[item.perpSym])
        }
        sortRows(&fastRows)
        await onFastPhase(fastRows)

        let toEnrich = selectSymbolsForDeepEnrichment(rows: fastRows)
        if !toEnrich.isEmpty {
            await withTaskGroup(of: (String, DeepMetrics).self) { group in
                var active = 0
                for item in toEnrich {
                    if active >= 6 {
                        if let (sym, dm) = await group.next() {
                            deepCache[sym] = dm
                            active -= 1
                        }
                    }
                    active += 1
                    group.addTask {
                        let dm = await self.fetchDeepForSymbol(perpSym: item.sym, quoteVol24h: item.vol24h)
                        return (item.sym, dm)
                    }
                }
                for await (sym, dm) in group {
                    deepCache[sym] = dm
                }
            }

            var enriched = matchedTokens.map { item in
                buildRow(token: item.token, perpSym: item.perpSym, mult: item.mult,
                         prem: premMap[item.perpSym], tick: tickMap[item.perpSym])
            }
            sortRows(&enriched)
            return enriched
        }
        return fastRows
    }

    private func selectSymbolsForDeepEnrichment(rows: [FuturesRow]) -> [(sym: String, vol24h: Double)] {
        let now = Date()
        let ranked = rows.sorted { a, b in
            let sa = abs(a.fundingRatePercent) * 40 + abs(a.change24hPercent) * 0.5
                + (a.marketCapUsd > 0 ? min(30, a.futuresVolume24hUsd / a.marketCapUsd * 4) : 0)
            let sb = abs(b.fundingRatePercent) * 40 + abs(b.change24hPercent) * 0.5
                + (b.marketCapUsd > 0 ? min(30, b.futuresVolume24hUsd / b.marketCapUsd * 4) : 0)
            return sa > sb
        }

        var chosenSet: Set<String> = []
        var chosen: [(String, Double)] = []
        for r in ranked.prefix(40) {
            if let dm = deepCache[r.perpSymbol], now.timeIntervalSince(dm.fetchedAt) < 180 { continue }
            if chosenSet.insert(r.perpSymbol).inserted {
                chosen.append((r.perpSymbol, r.futuresVolume24hUsd))
            }
        }
        if !rows.isEmpty {
            var rotAdded = 0
            for i in 0..<rows.count where rotAdded < 20 {
                let idx = (rotationCursor + i) % rows.count
                let r = rows[idx]
                if let dm = deepCache[r.perpSymbol], now.timeIntervalSince(dm.fetchedAt) < 300 { continue }
                if chosenSet.insert(r.perpSymbol).inserted {
                    chosen.append((r.perpSymbol, r.futuresVolume24hUsd))
                    rotAdded += 1
                }
            }
            rotationCursor = (rotationCursor + 20) % rows.count
        }
        return chosen
    }

    private func fetchDeepForSymbol(perpSym: String, quoteVol24h: Double) async -> DeepMetrics {
        var vol7d: Double? = nil
        var oiUsd: Double? = nil
        var oi1h: Double?  = nil
        var oi4h: Double?  = nil
        var oi24h: Double? = nil
        var topLs: Double? = nil
        var retLs: Double? = nil

        if let kl = try? await fetchFapiJSON(path: "/fapi/v1/klines?symbol=\(perpSym)&interval=1d&limit=8", timeout: 10) as? [[Any]],
           kl.count >= 2 {
            var sumPrev = 0.0
            var days = 0
            for i in 0..<(kl.count - 1) where kl[i].count > 7 {
                let qv = numVal(kl[i][7])
                if qv > 0 { sumPrev += qv; days += 1 }
            }
            if days > 0 {
                let avg7d = sumPrev / Double(days)
                let curVol = quoteVol24h > 0 ? quoteVol24h : (kl.last.flatMap { $0.count > 7 ? numVal($0[7]) : 0 } ?? 0)
                if avg7d > 0 && curVol > 0 { vol7d = curVol / avg7d }
            }
        }

        if let hist = try? await fetchFapiJSON(path: "/futures/data/openInterestHist?symbol=\(perpSym)&period=1h&limit=25", timeout: 10) as? [[String: Any]],
           let last = hist.last {
            let cur = numVal(last["sumOpenInterestValue"])
            if cur > 0 {
                oiUsd = cur
                if hist.count >= 2 {
                    let p1 = numVal(hist[hist.count - 2]["sumOpenInterestValue"])
                    if p1 > 0 { oi1h = 100.0 * (cur - p1) / p1 }
                }
                if hist.count >= 5 {
                    let p4 = numVal(hist[hist.count - 5]["sumOpenInterestValue"])
                    if p4 > 0 { oi4h = 100.0 * (cur - p4) / p4 }
                }
                if hist.count >= 3, let first = hist.first {
                    let p24 = numVal(first["sumOpenInterestValue"])
                    if p24 > 0 { oi24h = 100.0 * (cur - p24) / p24 }
                }
            }
        }

        if let topArr = try? await fetchFapiJSON(path: "/futures/data/topLongShortPositionRatio?symbol=\(perpSym)&period=1h&limit=1", timeout: 8) as? [[String: Any]],
           let last = topArr.last {
            let v = numVal(last["longShortRatio"])
            if v > 0 { topLs = v }
        }
        if let globArr = try? await fetchFapiJSON(path: "/futures/data/globalLongShortAccountRatio?symbol=\(perpSym)&period=1h&limit=1", timeout: 8) as? [[String: Any]],
           let last = globArr.last {
            let v = numVal(last["longShortRatio"])
            if v > 0 { retLs = v }
        }

        return DeepMetrics(volRatio7d: vol7d, oiUsd: oiUsd, oi1h: oi1h, oi4h: oi4h, oi24h: oi24h,
                           topLs: topLs, retailLs: retLs, fetchedAt: Date())
    }

    private func matchPerp(sym: String, cex: String, alphaPrice: Double, premMap: [String: [String: Any]]) -> (perp: String, mult: Int)? {
        var candidates: [(String, Int)] = []
        for base in [cex, sym] where !base.isEmpty {
            candidates.append((base + "USDT", 1))
            candidates.append(("1000" + base + "USDT", 1000))
            candidates.append(("1000000" + base + "USDT", 1_000_000))
        }
        for (perp, mult) in candidates {
            guard perpSymbols.contains(perp), let prem = premMap[perp] else { continue }
            let mark = numVal(prem["markPrice"])
            guard mark > 0 else { continue }
            let ratio = (mark / Double(mult)) / alphaPrice
            if ratio >= 0.58 && ratio <= 1.55 { return (perp, mult) }
        }
        return nil
    }

    private func buildRow(
        token: [String: Any],
        perpSym: String,
        mult: Int,
        prem: [String: Any]?,
        tick: [String: Any]?
    ) -> FuturesRow {
        let alphaSym  = strVal(token["symbol"])
        let alphaName = strVal(token["name"])
        let chainId   = strVal(token["chainId"])
        let chainName = normalizeChain(chainId: chainId, raw: strVal(token["chainName"]))
        let contract  = strVal(token["contractAddress"])
        let listedSpot = boolVal(token["listingCex"])

        let alphaPrice = numVal(token["price"])
        let markPrice  = prem.map { numVal($0["markPrice"]) } ?? 0
        let indexPrice = prem.map { numVal($0["indexPrice"]) } ?? 0
        let fundPct    = (prem.map { numVal($0["lastFundingRate"]) } ?? 0) * 100.0
        let basisPct   = (markPrice > 0 && indexPrice > 0) ? 100.0 * (markPrice - indexPrice) / indexPrice : 0
        let rule       = fundingRules[perpSym] ?? FundingRule(intervalHours: 8, floorPercent: -2.0)

        let chg24h     = tick.map { numVal($0["priceChangePercent"]) } ?? numVal(token["percentChange24h"])
        let futVol24h  = tick.map { numVal($0["quoteVolume"]) } ?? 0
        let mc         = numVal(token["marketCap"])
        let chainLiq   = numVal(token["liquidity"])

        let dm = deepCache[perpSym]
        let vol7d = dm?.volRatio7d
        let oiUsd = dm?.oiUsd
        let oi1h  = dm?.oi1h
        let oi4h  = dm?.oi4h
        let oi24h = dm?.oi24h
        let topLs = dm?.topLs
        let retLs = dm?.retailLs

        let oiToMc  = (oiUsd != nil && oiUsd! > 0 && mc > 0) ? (100.0 * oiUsd! / mc) : nil
        let oiToLiq = (oiUsd != nil && oiUsd! > 0 && chainLiq > 1_000) ? (oiUsd! / chainLiq) : nil

        var quadrant = "待加载OI"
        if oi1h != nil || oi24h != nil {
            let refOi = (oi1h != nil && abs(oi1h!) >= 2.0) ? oi1h! : (oi24h ?? 0)
            if chg24h >= 2.0 && refOi >= 3.0 { quadrant = "价涨OI增·多头强推" }
            else if chg24h >= 5.0 && refOi <= -3.0 { quadrant = "价涨OI减·空头回补" }
            else if chg24h <= -2.0 && refOi >= 3.0 { quadrant = "价跌OI增·主力开空" }
            else if chg24h <= -5.0 && refOi <= -3.0 { quadrant = "价跌OI减·多头出清" }
            else { quadrant = "震荡蓄势" }
        }

        let absFund = abs(fundPct)
        let cap = max(0.3, abs(rule.floorPercent))
        let extremeFund = absFund >= 0.50 || absFund >= cap * 0.65
        let hugeOi = (oi24h ?? 0) >= 100.0 || (oiToMc ?? 0) >= 65.0
        let adl: String
        if (extremeFund && hugeOi) || absFund >= 1.0 || (hugeOi && abs(chg24h) >= 40.0) { adl = "高" }
        else if absFund >= 0.15 || (oi24h ?? 0) >= 45.0 || abs(chg24h) >= 25.0 { adl = "中" }
        else { adl = "低" }

        var coreTags: [TagPill] = []
        var extraTags: [TagPill] = []
        var warnTags: [TagPill] = []
        var score = 18.0

        if let v7 = vol7d, v7 >= 1.5 {
            score += min(24.0, (v7 - 1.0) * 3.8)
            if v7 >= 2.5 { coreTags.append(TagPill(text: String(format: "放量 %.1fx", v7), tone: .amber)) }
        } else if mc > 0 && futVol24h / mc >= 1.5 {
            score += min(16.0, (futVol24h / mc) * 3.0)
        }

        if let o1 = oi1h, o1 >= 8.0 { score += min(12.0, o1 * 0.6) }
        if let o24 = oi24h, o24 >= 20.0 {
            score += min(15.0, o24 * 0.12)
            coreTags.append(TagPill(text: String(format: "OI飙升 +%.0f%%", o24), tone: .green))
            if let o1 = oi1h, o1 >= 12.0 {
                extraTags.append(TagPill(text: String(format: "1h OI +%.0f%%", o1), tone: .green))
            }
        } else if let o1 = oi1h, o1 >= 8.0 {
            coreTags.append(TagPill(text: String(format: "1h OI +%.0f%%", o1), tone: .green))
        }
        if let om = oiToMc, om >= 50.0 {
            score += 4.0
            extraTags.append(TagPill(text: String(format: "高控盘OI/MC %.0f%%", om), tone: .cyan))
        }

        if fundPct <= -0.05 {
            score += min(20.0, abs(fundPct) * 28.0)
            coreTags.append(TagPill(text: fundPct <= -0.12 ? "极负费率轧空" : "负费率逼空",
                                    tone: fundPct <= -0.12 ? .green : .cyan))
        }
        if rule.intervalHours <= 4 && fundPct < -0.02 {
            score += 4.0
            extraTags.append(TagPill(text: "\(rule.intervalHours)h高频结算", tone: .cyan))
        } else if basisPct <= -0.35 {
            score += 3.0
            extraTags.append(TagPill(text: String(format: "贴水 %.2f%%", basisPct), tone: .cyan))
        }

        if let tl = topLs, let rl = retLs {
            if tl >= 1.30 && rl <= 0.78 {
                score += 11.0
                coreTags.append(TagPill(text: "大户多·散户空", tone: .purple))
            } else if chg24h >= 25.0 && tl < 0.90 && rl > 1.35 {
                score -= 8.0
                warnTags.append(TagPill(text: "大户转空背离", tone: .red))
            }
        }
        if !listedSpot { score += 3.0 }

        let oiExhausting = (oi1h ?? 0) <= -4.0 && chg24h >= 18.0
        let overextended = chg24h >= 45.0 || (chg24h >= 28.0 && fundPct >= -0.012) || oiExhausting
        let stage: SignalStage
        if overextended {
            stage = .trap
            score -= (chg24h >= 60.0 ? 12.0 : 7.0)
            warnTags.insert(TagPill(text: "追高防画门", tone: .red), at: 0)
        } else if chg24h <= -10.0 && (oi1h ?? 0) >= 5.0 {
            stage = .bear
            score = min(score, 48.0)
            warnTags.insert(TagPill(text: "主力加空砸盘", tone: .red), at: 0)
        } else if chg24h >= -6.0 && chg24h <= 22.0
                    && ((vol7d ?? 0) >= 2.2 || (oi24h ?? 0) >= 25.0 || (oi1h ?? 0) >= 8.0 || fundPct <= -0.10) {
            stage = .sweet
            score += 9.0
        } else if score >= 52.0 || chg24h >= 18.0 {
            stage = .strong
        } else {
            stage = .normal
        }

        var tags = coreTags
        for wt in warnTags {
            if tags.count >= 4 { tags[tags.count - 1] = wt } else { tags.append(wt) }
        }
        for et in extraTags where tags.count < 4 { tags.append(et) }
        if tags.isEmpty {
            tags.append(TagPill(text: listedSpot ? "期现同步" : "纯Alpha合约", tone: .muted))
        }

        let finalScore = Int((max(5.0, min(99.0, score))).rounded())
        return FuturesRow(
            alphaSymbol: alphaSym, alphaName: alphaName, perpSymbol: perpSym, multiplier: mult,
            chainId: chainId, chainName: chainName, contractAddress: contract, listedBinanceSpot: listedSpot,
            markPrice: markPrice, indexPrice: indexPrice, alphaSpotPrice: alphaPrice, basisPercent: basisPct,
            change24hPercent: chg24h, marketCapUsd: mc, chainLiquidityUsd: chainLiq, futuresVolume24hUsd: futVol24h,
            volumeRatio7d: vol7d, fundingRatePercent: fundPct, fundingIntervalHours: rule.intervalHours,
            openInterestUsd: oiUsd, oiChange1hPercent: oi1h, oiChange4hPercent: oi4h, oiChange24hPercent: oi24h,
            oiToMarketCapPercent: oiToMc, oiToChainLiqRatio: oiToLiq, topTraderLsRatio: topLs, retailLsRatio: retLs,
            quadrantLabel: quadrant, adlRisk: adl, stage: stage, potentialScore: finalScore,
            tags: tags, deepLoaded: dm != nil
        )
    }

    private func ensureExchangeAndFundingInfo() async throws {
        let now = Date()
        if perpSymbols.isEmpty || now.timeIntervalSince(exchangeInfoAt) >= 1800 {
            if let exch = try await fetchFapiJSON(path: "/fapi/v1/exchangeInfo", timeout: 20) as? [String: Any],
               let syms = exch["symbols"] as? [[String: Any]] {
                var set: Set<String> = []
                for s in syms {
                    if strVal(s["contractType"]) == "PERPETUAL"
                        && strVal(s["quoteAsset"]) == "USDT"
                        && strVal(s["status"]) == "TRADING" {
                        set.insert(strVal(s["symbol"]))
                    }
                }
                if !set.isEmpty {
                    perpSymbols = set
                    exchangeInfoAt = now
                }
            }
        }
        if fundingRules.isEmpty {
            if let finfo = try? await fetchFapiJSON(path: "/fapi/v1/fundingInfo", timeout: 12) as? [[String: Any]] {
                var map: [String: FundingRule] = [:]
                for m in finfo {
                    let sym = strVal(m["symbol"])
                    let hrs = Int(numVal(m["fundingIntervalHours"]))
                    let flr = numVal(m["adjustedFundingRateFloor"]) * 100.0
                    map[sym] = FundingRule(intervalHours: hrs > 0 ? hrs : 8, floorPercent: flr < 0 ? flr : -2.0)
                }
                fundingRules = map
            }
        }
    }

    private func sortRows(_ rows: inout [FuturesRow]) {
        rows.sort {
            if $0.potentialScore != $1.potentialScore { return $0.potentialScore > $1.potentialScore }
            return $0.futuresVolume24hUsd > $1.futuresVolume24hUsd
        }
    }

    private func normalizeChain(chainId: String, raw: String) -> String {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if !trimmed.isEmpty {
            if trimmed.caseInsensitiveCompare("BNB Smart Chain") == .orderedSame
                || trimmed.caseInsensitiveCompare("BSC") == .orderedSame { return "BSC" }
            return trimmed
        }
        switch chainId {
        case "56": return "BSC"
        case "1": return "Ethereum"
        case "8453": return "Base"
        case "42161": return "Arbitrum"
        case "501", "solana", "CT_501": return "Solana"
        case "784", "sui", "CT_784": return "Sui"
        case "146": return "Sonic"
        default: return chainId.isEmpty ? "Multi" : "Chain-\(chainId)"
        }
    }

    private func fetchFapiJSON(path: String, timeout: TimeInterval) async throws -> Any {
        let firstIdx = preferredBaseIndex
        do {
            return try await fetchJSON(url: fapiBases[firstIdx] + path, timeout: timeout)
        } catch {
            for idx in fapiBases.indices where idx != firstIdx {
                if let res = try? await fetchJSON(url: fapiBases[idx] + path, timeout: timeout) {
                    preferredBaseIndex = idx
                    return res
                }
            }
            throw error
        }
    }

    private func fetchJSON(url: String, timeout: TimeInterval) async throws -> Any {
        guard let u = URL(string: url) else { throw URLError(.badURL) }
        var req = URLRequest(url: u, timeoutInterval: timeout)
        req.setValue("application/json", forHTTPHeaderField: "Accept")
        req.setValue("Mozilla/5.0 AlphaDesk-iOS/5.2", forHTTPHeaderField: "User-Agent")
        let (data, resp) = try await URLSession.shared.data(for: req)
        guard let http = resp as? HTTPURLResponse, http.statusCode == 200 else {
            throw URLError(.badServerResponse)
        }
        return try JSONSerialization.jsonObject(with: data)
    }

    private func strVal(_ any: Any?) -> String {
        if let s = any as? String { return s }
        if let n = any as? NSNumber { return n.stringValue }
        return ""
    }

    private func numVal(_ any: Any?) -> Double {
        if let d = any as? Double { return d }
        if let n = any as? NSNumber { return n.doubleValue }
        if let s = any as? String, let d = Double(s) { return d }
        return 0
    }

    private func boolVal(_ any: Any?) -> Bool {
        if let b = any as? Bool { return b }
        if let n = any as? NSNumber { return n.boolValue }
        if let s = any as? String { return s == "true" || s == "1" }
        return false
    }
}
