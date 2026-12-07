import Foundation
import SwiftUI

enum PillTone: String, Codable, Sendable {
    case amber, green, cyan, purple, red, muted

    var fill: Color {
        switch self {
        case .amber:  return Color(red: 0.22, green: 0.16, blue: 0.07)
        case .green:  return Color(red: 0.06, green: 0.21, blue: 0.16)
        case .cyan:   return Color(red: 0.06, green: 0.17, blue: 0.25)
        case .purple: return Color(red: 0.18, green: 0.11, blue: 0.28)
        case .red:    return Color(red: 0.25, green: 0.09, blue: 0.12)
        case .muted:  return Color(red: 0.14, green: 0.17, blue: 0.21)
        }
    }

    var border: Color {
        switch self {
        case .amber:  return Color(red: 0.68, green: 0.45, blue: 0.12)
        case .green:  return Color(red: 0.14, green: 0.60, blue: 0.42)
        case .cyan:   return Color(red: 0.18, green: 0.52, blue: 0.72)
        case .purple: return Color(red: 0.52, green: 0.34, blue: 0.82)
        case .red:    return Color(red: 0.72, green: 0.22, blue: 0.28)
        case .muted:  return Color(red: 0.26, green: 0.30, blue: 0.36)
        }
    }

    var foreground: Color {
        switch self {
        case .amber:  return Color(red: 0.98, green: 0.74, blue: 0.28)
        case .green:  return Color(red: 0.20, green: 0.86, blue: 0.60)
        case .cyan:   return Color(red: 0.36, green: 0.78, blue: 0.98)
        case .purple: return Color(red: 0.76, green: 0.60, blue: 0.99)
        case .red:    return Color(red: 0.99, green: 0.42, blue: 0.48)
        case .muted:  return Color(red: 0.64, green: 0.68, blue: 0.74)
        }
    }
}

struct TagPill: Identifiable, Hashable, Sendable {
    var id: String { text + ":" + tone.rawValue }
    let text: String
    let tone: PillTone
}

enum SignalStage: String, Sendable {
    case sweet  = "SWEET"
    case strong = "STRONG"
    case trap   = "TRAP"
    case bear   = "BEAR"
    case normal = "NORMAL"

    var label: String {
        switch self {
        case .sweet:  return "起爆甜区"
        case .strong: return "强异动"
        case .trap:   return "追高防画门"
        case .bear:   return "空头主导"
        case .normal: return "常规跟踪"
        }
    }

    var color: Color {
        switch self {
        case .sweet:  return Color(red: 0.09, green: 0.78, blue: 0.52)
        case .strong: return Color(red: 0.95, green: 0.66, blue: 0.20)
        case .trap:   return Color(red: 0.93, green: 0.31, blue: 0.36)
        case .bear:   return Color(red: 0.64, green: 0.44, blue: 0.97)
        case .normal: return Color(red: 0.54, green: 0.59, blue: 0.65)
        }
    }
}

struct FuturesRow: Identifiable, Hashable, Sendable {
    var id: String { perpSymbol }
    let alphaSymbol: String
    let alphaName: String
    let perpSymbol: String
    let multiplier: Int
    let chainId: String
    let chainName: String
    let contractAddress: String
    let listedBinanceSpot: Bool
    let markPrice: Double
    let indexPrice: Double
    let alphaSpotPrice: Double
    let basisPercent: Double
    let change24hPercent: Double
    let marketCapUsd: Double
    let chainLiquidityUsd: Double
    let futuresVolume24hUsd: Double
    let volumeRatio7d: Double?
    let fundingRatePercent: Double
    let fundingIntervalHours: Int
    let openInterestUsd: Double?
    let oiChange1hPercent: Double?
    let oiChange4hPercent: Double?
    let oiChange24hPercent: Double?
    let oiToMarketCapPercent: Double?
    let oiToChainLiqRatio: Double?
    let topTraderLsRatio: Double?
    let retailLsRatio: Double?
    let quadrantLabel: String
    let adlRisk: String
    let stage: SignalStage
    let potentialScore: Int
    let tags: [TagPill]
    let deepLoaded: Bool
}

struct HolderItem: Identifiable, Sendable {
    var id: String { address }
    let address: String
    let percent: Double
    let entityLabel: String
    let isExcludedCustodyOrPool: Bool
}

struct BSCChipSummary: Identifiable, Sendable {
    var id: String { contractAddress }
    let symbol: String
    let name: String
    let contractAddress: String
    let priceUsd: Double
    let change24h: Double
    let holderCount: Int
    let binanceAlphaPercent: Double
    let binanceAlphaDelta: Double
    let realWhaleTop10Percent: Double
    let creatorPercent: Double
    let buyTaxPercent: Double
    let sellTaxPercent: Double
    let isHoneypot: Bool
    let isMintable: Bool
    let holders: [HolderItem]
    let updatedAt: Date
}

enum Fmt {
    static func price(_ x: Double) -> String {
        guard x.isFinite && x > 0 else { return "—" }
        if x >= 100 { return String(format: "%.2f", x) }
        if x >= 1   { return String(format: "%.4f", x) }
        if x >= 0.01 { return String(format: "%.5f", x) }
        if x >= 0.00001 { return String(format: "%.6f", x) }
        return String(format: "%.3e", x)
    }

    static func compact(_ x: Double) -> String {
        guard x.isFinite && x >= 0 else { return "—" }
        if x >= 1_000_000_000 { return String(format: "%.2fB", x / 1_000_000_000) }
        if x >= 1_000_000     { return String(format: "%.2fM", x / 1_000_000) }
        if x >= 1_000         { return String(format: "%.1fK", x / 1_000) }
        return String(format: "%.0f", x)
    }

    static func pct(_ x: Double, digits: Int = 2) -> String {
        guard x.isFinite else { return "—" }
        return String(format: "%+.*f%%", digits, x)
    }

    static func shortAddr(_ addr: String) -> String {
        guard addr.count > 10 else { return addr }
        return "\(addr.prefix(6))...\(addr.suffix(4))"
    }

    static func weightedTweetLength(_ text: String) -> Int {
        var weight = 0
        for scalar in text.unicodeScalars {
            let v = scalar.value
            if (v <= 0x10FF) || (v >= 0x2000 && v <= 0x200D) || (v >= 0x2010 && v <= 0x201F) {
                weight += 1
            } else {
                weight += 2
            }
        }
        return weight
    }
}

enum Theme {
    static let bgOuter    = Color(red: 0.05, green: 0.07, blue: 0.09)
    static let bgCard     = Color(red: 0.09, green: 0.11, blue: 0.15)
    static let bgElevated = Color(red: 0.12, green: 0.15, blue: 0.20)
    static let border     = Color(red: 0.18, green: 0.22, blue: 0.28)
    static let textMain   = Color(red: 0.94, green: 0.96, blue: 0.98)
    static let textMuted  = Color(red: 0.55, green: 0.60, blue: 0.67)
    static let emerald    = Color(red: 0.09, green: 0.78, blue: 0.52)
    static let amber      = Color(red: 0.95, green: 0.66, blue: 0.20)
    static let crimson    = Color(red: 0.93, green: 0.31, blue: 0.36)
}
