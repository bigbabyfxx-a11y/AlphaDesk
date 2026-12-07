import SwiftUI

enum StageFilterOption: String, CaseIterable, Identifiable {
    case all      = "全部"
    case sweet    = "起爆甜区"
    case squeeze  = "极负费率"
    case oi1h     = "1h OI突增"
    case whaleDiv = "大户多·散空"
    case pureAlpha = "★纯Alpha"
    case trap     = "防画门"

    var id: String { rawValue }
}

enum SortOption: String, CaseIterable, Identifiable {
    case score  = "按潜力分"
    case oi1h   = "按1h OI增幅"
    case fund   = "按负费率逼空"
    case vol7d  = "按7日量比"
    case vol24h = "按24h成交额"

    var id: String { rawValue }
}

@MainActor
final class AppState: ObservableObject {
    @Published var futuresRows: [FuturesRow] = []
    @Published var isLoadingFutures = false
    @Published var statusMessage = "下拉或点击刷新，实时扫描全链 Alpha 永续合约异动"
    @Published var lastUpdated: Date? = nil
    @Published var starredBscAddresses: Set<String> = []

    private let starStorageKey = "alphadesk.ios.starredBsc"

    init() {
        if let saved = UserDefaults.standard.stringArray(forKey: starStorageKey) {
            starredBscAddresses = Set(saved.map { $0.lowercased() })
        }
    }

    func toggleStarBsc(_ addr: String) {
        let key = addr.lowercased()
        guard key.hasPrefix("0x") && key.count == 42 else { return }
        if starredBscAddresses.contains(key) {
            starredBscAddresses.remove(key)
        } else {
            starredBscAddresses.insert(key)
        }
        UserDefaults.standard.set(Array(starredBscAddresses).sorted(), forKey: starStorageKey)
    }

    func refreshFutures() async {
        guard !isLoadingFutures else { return }
        isLoadingFutures = true
        statusMessage = "正在并行拉取全链 Alpha 与币安 U本位合约量比 / 多周期 OI / 多空比…"
        do {
            let finalRows = try await AlphaFuturesEngine.shared.refreshAll { [weak self] fast in
                self?.futuresRows = fast
                self?.statusMessage = "已加载基础行情 (\(fast.count) 条)，正在并发穿透 7日量比与 OI…"
            }
            futuresRows = finalRows
            lastUpdated = Date()
            let sweetCnt = finalRows.filter { $0.stage == .sweet }.count
            let sqzCnt   = finalRows.filter { $0.fundingRatePercent <= -0.10 }.count
            statusMessage = "全链 \(finalRows.count) 条 · 起爆甜区 \(sweetCnt) · 极负费率 \(sqzCnt)"
        } catch {
            statusMessage = "刷新失败：\(error.localizedDescription)（请确认手机网络可访问币安公开接口）"
        }
        isLoadingFutures = false
    }
}

struct FuturesRankView: View {
    @ObservedObject var state: AppState
    @State private var chainFilter = "全部公链"
    @State private var stageFilter: StageFilterOption = .all
    @State private var sortOption: SortOption = .score
    @State private var searchText = ""
    @State private var selectedRow: FuturesRow? = nil

    private let chains = ["全部公链", "BSC", "Ethereum", "Solana", "Base", "Arbitrum", "Sui"]

    private var filteredRows: [FuturesRow] {
        var list = state.futuresRows.filter { r in
            if chainFilter != "全部公链" && r.chainName.caseInsensitiveCompare(chainFilter) != .orderedSame {
                return false
            }
            switch stageFilter {
            case .all: break
            case .sweet:    if r.stage != .sweet { return false }
            case .squeeze:  if !(r.fundingRatePercent <= -0.10) { return false }
            case .oi1h:     if !((r.oiChange1hPercent ?? -999) >= 8.0) { return false }
            case .whaleDiv: if !((r.topTraderLsRatio ?? 0) >= 1.30 && (r.retailLsRatio ?? 99) <= 0.78) { return false }
            case .pureAlpha: if r.listedBinanceSpot { return false }
            case .trap:     if r.stage != .trap { return false }
            }
            if !searchText.trimmingCharacters(in: .whitespaces).isEmpty {
                let q = searchText.lowercased()
                let hay = "\(r.alphaSymbol) \(r.alphaName) \(r.perpSymbol) \(r.chainName)".lowercased()
                if !hay.contains(q) { return false }
            }
            return true
        }

        switch sortOption {
        case .score:
            list.sort { $0.potentialScore != $1.potentialScore ? $0.potentialScore > $1.potentialScore : $0.futuresVolume24hUsd > $1.futuresVolume24hUsd }
        case .oi1h:
            list.sort { ($0.oiChange1hPercent ?? -9999) > ($1.oiChange1hPercent ?? -9999) }
        case .fund:
            list.sort { $0.fundingRatePercent < $1.fundingRatePercent }
        case .vol7d:
            list.sort { ($0.volumeRatio7d ?? -1) > ($1.volumeRatio7d ?? -1) }
        case .vol24h:
            list.sort { $0.futuresVolume24hUsd > $1.futuresVolume24hUsd }
        }
        return list
    }

    var body: some View {
        NavigationStack {
            ZStack {
                Theme.bgOuter.ignoresSafeArea()
                VStack(spacing: 8) {
                    summaryHeader
                    filterStrip

                    if state.futuresRows.isEmpty && state.isLoadingFutures {
                        Spacer()
                        ProgressView("正在拉取全链 Alpha × 永续合约排行…")
                            .tint(Theme.emerald)
                            .foregroundStyle(Theme.textMuted)
                        Spacer()
                    } else {
                        ScrollView {
                            LazyVStack(spacing: 10) {
                                ForEach(filteredRows) { row in
                                    ContractRowCard(row: row)
                                        .onTapGesture { selectedRow = row }
                                }
                            }
                            .padding(.horizontal, 12)
                            .padding(.bottom, 20)
                        }
                        .refreshable {
                            await state.refreshFutures()
                        }
                    }
                }
            }
            .navigationTitle("◈ Alpha 合约异动")
            #if os(iOS)
            .navigationBarTitleDisplayMode(.inline)
            #endif
            .searchable(text: $searchText, prompt: "搜索代币 / 公链 / 合约")
            .toolbar {
                ToolbarItem(placement: .automatic) {
                    Menu {
                        Picker("公链", selection: $chainFilter) {
                            ForEach(chains, id: \.self) { Text($0).tag($0) }
                        }
                        Picker("排序", selection: $sortOption) {
                            ForEach(SortOption.allCases) { Text($0.rawValue).tag($0) }
                        }
                    } label: {
                        Label("筛选排序", systemImage: "line.3.horizontal.decrease.circle")
                            .foregroundStyle(Theme.emerald)
                    }
                }
                ToolbarItem(placement: .automatic) {
                    Button {
                        Task { await state.refreshFutures() }
                    } label: {
                        if state.isLoadingFutures {
                            ProgressView().tint(Theme.emerald)
                        } else {
                            Image(systemName: "arrow.clockwise")
                                .foregroundStyle(Theme.emerald)
                        }
                    }
                }
            }
            .sheet(item: $selectedRow) { row in
                FuturesDetailSheet(row: row, state: state)
            }
            .task {
                if state.futuresRows.isEmpty {
                    await state.refreshFutures()
                }
            }
        }
    }

    private var summaryHeader: some View {
        let sweetCount = state.futuresRows.filter { $0.stage == .sweet }.count
        let sqzCount   = state.futuresRows.filter { $0.fundingRatePercent <= -0.10 }.count
        let top1h = state.futuresRows.compactMap { r -> (String, Double)? in
            guard let o1 = r.oiChange1hPercent else { return nil }
            return (r.alphaSymbol, o1)
        }.max(by: { $0.1 < $1.1 })

        return VStack(alignment: .leading, spacing: 6) {
            HStack(spacing: 8) {
                MiniKpiTile(title: "全链合约", value: "\(state.futuresRows.count)", color: Theme.textMain)
                MiniKpiTile(title: "起爆甜区", value: "\(sweetCount)", color: Theme.emerald)
                MiniKpiTile(title: "极负费率", value: "\(sqzCount)", color: Color(red: 0.36, green: 0.78, blue: 0.98))
                MiniKpiTile(title: "最强1h OI",
                            value: top1h.map { "$\($0.0) \(String(format: "%+.0f%%", $0.1))" } ?? "—",
                            color: Theme.amber)
            }
            Text(state.statusMessage)
                .font(.caption2)
                .foregroundStyle(Theme.textMuted)
                .lineLimit(1)
        }
        .padding(.horizontal, 12)
        .padding(.top, 4)
    }

    private var filterStrip: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 8) {
                ForEach(StageFilterOption.allCases) { opt in
                    let active = (stageFilter == opt)
                    Button {
                        stageFilter = opt
                    } label: {
                        Text(opt.rawValue)
                            .font(.caption.weight(.semibold))
                            .padding(.horizontal, 11)
                            .padding(.vertical, 6)
                            .background(active ? Theme.emerald.opacity(0.22) : Theme.bgCard)
                            .foregroundStyle(active ? Theme.emerald : Theme.textMuted)
                            .overlay(
                                RoundedRectangle(cornerRadius: 14)
                                    .stroke(active ? Theme.emerald : Theme.border, lineWidth: 1)
                            )
                            .clipShape(RoundedRectangle(cornerRadius: 14))
                    }
                }
            }
            .padding(.horizontal, 12)
        }
    }
}

private struct MiniKpiTile: View {
    let title: String
    let value: String
    let color: Color

    var body: some View {
        VStack(alignment: .leading, spacing: 3) {
            Text(title)
                .font(.system(size: 10))
                .foregroundStyle(Theme.textMuted)
            Text(value)
                .font(.system(size: 13, weight: .bold))
                .foregroundStyle(color)
                .lineLimit(1)
                .minimumScaleFactor(0.75)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(.horizontal, 9)
        .padding(.vertical, 7)
        .background(Theme.bgCard)
        .overlay(RoundedRectangle(cornerRadius: 10).stroke(Theme.border, lineWidth: 1))
        .clipShape(RoundedRectangle(cornerRadius: 10))
    }
}

struct ContractRowCard: View {
    let row: FuturesRow

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            // Top Line: Symbol + Chain + Stage/Score
            HStack(alignment: .center) {
                HStack(spacing: 6) {
                    Text(row.multiplier > 1 ? "$\(row.alphaSymbol)·\(row.multiplier)X" : "$\(row.alphaSymbol)")
                        .font(.system(size: 17, weight: .bold))
                        .foregroundStyle(Theme.textMain)
                    Text(row.chainName)
                        .font(.system(size: 10, weight: .bold))
                        .padding(.horizontal, 6)
                        .padding(.vertical, 2)
                        .background(Theme.bgElevated)
                        .foregroundStyle(Color(red: 0.68, green: 0.76, blue: 0.88))
                        .clipShape(RoundedRectangle(cornerRadius: 5))
                    if !row.listedBinanceSpot {
                        Text("★纯Alpha")
                            .font(.system(size: 10, weight: .semibold))
                            .foregroundStyle(Theme.emerald)
                    }
                }
                Spacer()
                HStack(spacing: 7) {
                    AdlBadge(adl: row.adlRisk)
                    ScoreBarBadge(score: row.potentialScore, stage: row.stage)
                }
            }

            // Middle Metrics Grid
            HStack(spacing: 0) {
                metricCol(label: "合约价 / 24H",
                          top: "$\(Fmt.price(row.markPrice))",
                          topColor: Theme.textMain,
                          bottom: Fmt.pct(row.change24hPercent),
                          bottomColor: row.change24hPercent >= 0 ? Theme.emerald : Theme.crimson,
                          align: .leading)
                Spacer()
                metricCol(label: "市值 / 24H量",
                          top: row.marketCapUsd > 0 ? "$\(Fmt.compact(row.marketCapUsd))" : "—",
                          topColor: Theme.textMain,
                          bottom: "量 $\(Fmt.compact(row.futuresVolume24hUsd))",
                          bottomColor: Theme.textMuted,
                          align: .trailing)
                Spacer()
                metricCol(label: "量能异动",
                          top: row.volumeRatio7d.map { String(format: "%.1fx", $0) } ?? "…",
                          topColor: (row.volumeRatio7d ?? 0) >= 3.0 ? Theme.amber : Theme.textMain,
                          bottom: "7日量比",
                          bottomColor: Theme.textMuted,
                          align: .trailing)
                Spacer()
                let fTxt = String(format: "%+.3f%%", row.fundingRatePercent)
                    + (row.fundingIntervalHours < 8 ? "(\(row.fundingIntervalHours)h)" : "")
                let oiTxt = row.oiChange1hPercent != nil
                    ? String(format: "1h %+.0f%% / 24h %@", row.oiChange1hPercent!,
                             row.oiChange24hPercent.map { String(format: "%+.0f%%", $0) } ?? "—")
                    : (row.oiChange24hPercent.map { String(format: "OI %+.0f%%", $0) } ?? "OI —")
                metricCol(label: "费率 / OI",
                          top: fTxt,
                          topColor: row.fundingRatePercent <= -0.05 ? Theme.emerald : (row.fundingRatePercent >= 0.08 ? Theme.crimson : Theme.textMain),
                          bottom: oiTxt,
                          bottomColor: (row.oiChange24hPercent ?? 0) >= 20.0 ? Theme.emerald : Theme.textMuted,
                          align: .trailing)
            }

            // Bottom Signal Pills
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 6) {
                    ForEach(row.tags) { pill in
                        Text(pill.text)
                            .font(.system(size: 11, weight: .bold))
                            .padding(.horizontal, 8)
                            .padding(.vertical, 3)
                            .background(pill.tone.fill)
                            .foregroundStyle(pill.tone.foreground)
                            .overlay(RoundedRectangle(cornerRadius: 6).stroke(pill.tone.border, lineWidth: 1))
                            .clipShape(RoundedRectangle(cornerRadius: 6))
                    }
                }
            }
        }
        .padding(12)
        .background(Theme.bgCard)
        .overlay(RoundedRectangle(cornerRadius: 14).stroke(Theme.border, lineWidth: 1))
        .clipShape(RoundedRectangle(cornerRadius: 14))
    }

    private func metricCol(label: String, top: String, topColor: Color, bottom: String, bottomColor: Color, align: HorizontalAlignment) -> some View {
        VStack(alignment: align, spacing: 2) {
            Text(top)
                .font(.system(size: 13, weight: .bold))
                .foregroundStyle(topColor)
                .lineLimit(1)
            Text(bottom)
                .font(.system(size: 11, weight: .semibold))
                .foregroundStyle(bottomColor)
                .lineLimit(1)
        }
    }
}

private struct AdlBadge: View {
    let adl: String
    var body: some View {
        let tone: PillTone = adl == "高" ? .red : (adl == "中" ? .amber : .muted)
        Text("ADL\(adl)")
            .font(.system(size: 10, weight: .bold))
            .padding(.horizontal, 6)
            .padding(.vertical, 3)
            .background(tone.fill)
            .foregroundStyle(tone.foreground)
            .overlay(RoundedRectangle(cornerRadius: 6).stroke(tone.border, lineWidth: 1))
            .clipShape(RoundedRectangle(cornerRadius: 6))
    }
}

private struct ScoreBarBadge: View {
    let score: Int
    let stage: SignalStage

    var body: some View {
        HStack(spacing: 6) {
            Circle()
                .fill(stage.color)
                .frame(width: 7, height: 7)
            ZStack(alignment: .leading) {
                Capsule().fill(Color(red: 0.16, green: 0.20, blue: 0.26)).frame(width: 40, height: 6)
                Capsule().fill(stage.color).frame(width: max(5, 40 * CGFloat(score) / 100.0), height: 6)
            }
            Text("\(score)")
                .font(.system(size: 16, weight: .heavy))
                .foregroundStyle(stage.color)
        }
    }
}

struct FuturesDetailSheet: View {
    let row: FuturesRow
    @ObservedObject var state: AppState
    @Environment(\.dismiss) private var dismiss
    @Environment(\.openURL) private var openURL
    @State private var bscCustodyPct: Double? = nil
    @State private var copied = false

    var body: some View {
        NavigationStack {
            ZStack {
                Theme.bgOuter.ignoresSafeArea()
                ScrollView {
                    VStack(alignment: .leading, spacing: 14) {
                        // Hero Card
                        VStack(alignment: .leading, spacing: 8) {
                            HStack {
                                Text("$\(row.alphaSymbol) · \(row.perpSymbol)")
                                    .font(.title3.bold())
                                    .foregroundStyle(Theme.textMain)
                                Spacer()
                                Text("\(row.stage.label) · \(row.potentialScore)分")
                                    .font(.subheadline.bold())
                                    .foregroundStyle(row.stage.color)
                            }
                            Text("\(row.alphaName)  |  公链：\(row.chainName)  |  \(row.listedBinanceSpot ? "已上主站现货" : "★ 纯Alpha合约(无主站现货)")")
                                .font(.caption)
                                .foregroundStyle(Theme.textMuted)
                            Text("四象限判定：\(row.quadrantLabel)")
                                .font(.caption.bold())
                                .foregroundStyle(Theme.emerald)
                        }
                        .padding(14)
                        .background(Theme.bgCard)
                        .clipShape(RoundedRectangle(cornerRadius: 14))

                        // Section 1: Prices & Funding
                        detailCard(title: "1. 期现三价与费率逼空") {
                            kvRow("合约标记价 (Mark)", "$\(Fmt.price(row.markPrice)) (\(Fmt.pct(row.change24hPercent)))")
                            kvRow("现货指数价 (Index)", "$\(Fmt.price(row.indexPrice))")
                            kvRow("链上 Alpha 现价", "$\(Fmt.price(row.alphaSpotPrice))")
                            kvRow("期现基差 (Basis)", Fmt.pct(row.basisPercent, digits: 3))
                            kvRow("资金费率与周期", String(format: "%+.4f%% (每 %dh 结算)", row.fundingRatePercent, row.fundingIntervalHours))
                            kvRow("ADL 自动减仓风险", row.adlRisk)
                        }

                        // Section 2: OI & Leverage
                        detailCard(title: "2. 持仓量 (OI) 与期现杠杆撬动比") {
                            kvRow("当前总持仓 (OI)", row.openInterestUsd.map { "$\(Fmt.compact($0))" } ?? "待加载")
                            kvRow("24H 合约成交额", "$\(Fmt.compact(row.futuresVolume24hUsd))")
                            kvRow("7日合约量比", row.volumeRatio7d.map { String(format: "%.2fx", $0) } ?? "—")
                            kvRow("1h / 4h / 24h OI",
                                  "\(row.oiChange1hPercent.map { Fmt.pct($0, digits: 1) } ?? "—") / \(row.oiChange4hPercent.map { Fmt.pct($0, digits: 1) } ?? "—") / \(row.oiChange24hPercent.map { Fmt.pct($0, digits: 1) } ?? "—")")
                            kvRow("流通市值 / OI占市值",
                                  "$\(Fmt.compact(row.marketCapUsd))  (\(row.oiToMarketCapPercent.map { String(format: "%.1f%%", $0) } ?? "—"))")
                            kvRow("链上池子 / 期现撬动比",
                                  "$\(Fmt.compact(row.chainLiquidityUsd))  (\(row.oiToChainLiqRatio.map { String(format: "%.1fx", $0) } ?? "—"))")
                        }

                        // Section 3: L/S & BSC Custody
                        detailCard(title: "3. 大户 vs 散户多空比 & 链上联动") {
                            kvRow("大户持仓多空比", row.topTraderLsRatio.map { String(format: "%.2f", $0) } ?? "—")
                            kvRow("全网散户账户多空比", row.retailLsRatio.map { String(format: "%.2f", $0) } ?? "—")
                            if row.chainId == "56" {
                                kvRow("BSC 币安Alpha总仓(0x73d8)",
                                      bscCustodyPct.map { String(format: "锁定总量 %.2f%%", $0) } ?? "正在链上读取…")
                            }
                            if !row.contractAddress.isEmpty {
                                kvRow("链上合约地址", Fmt.shortAddr(row.contractAddress))
                            }
                        }

                        // Action Buttons
                        VStack(spacing: 10) {
                            Button {
                                if let u = URL(string: "https://www.binance.com/zh-CN/futures/\(row.perpSymbol)") {
                                    openURL(u)
                                }
                            } label: {
                                Label("在币安打开 \(row.perpSymbol) 永续合约", systemImage: "chart.xyaxis.line")
                                    .font(.subheadline.bold())
                                    .frame(maxWidth: .infinity)
                                    .padding(.vertical, 12)
                                    .background(Theme.emerald)
                                    .foregroundStyle(.white)
                                    .clipShape(RoundedRectangle(cornerRadius: 12))
                            }

                            HStack(spacing: 10) {
                                if !row.contractAddress.isEmpty {
                                    Button {
                                        copyStringToClipboard(row.contractAddress)
                                        copied = true
                                    } label: {
                                        Label(copied ? "已复制合约" : "复制代币合约", systemImage: "doc.on.doc")
                                            .font(.caption.bold())
                                            .frame(maxWidth: .infinity)
                                            .padding(.vertical, 11)
                                            .background(Theme.bgElevated)
                                            .foregroundStyle(Theme.textMain)
                                            .clipShape(RoundedRectangle(cornerRadius: 10))
                                    }
                                }
                                if row.chainId == "56" && row.contractAddress.count == 42 {
                                    let starred = state.starredBscAddresses.contains(row.contractAddress.lowercased())
                                    Button {
                                        state.toggleStarBsc(row.contractAddress)
                                    } label: {
                                        Label(starred ? "★ 已在BSC筹码自选" : "☆ 加入BSC筹码追踪", systemImage: "star.fill")
                                            .font(.caption.bold())
                                            .frame(maxWidth: .infinity)
                                            .padding(.vertical, 11)
                                            .background(Theme.bgElevated)
                                            .foregroundStyle(starred ? Theme.amber : Theme.textMain)
                                            .clipShape(RoundedRectangle(cornerRadius: 10))
                                    }
                                }
                            }
                        }
                    }
                    .padding(14)
                }
            }
            .navigationTitle("合约 × 链上作战卡")
            #if os(iOS)
            .navigationBarTitleDisplayMode(.inline)
            #endif
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button("关闭") { dismiss() }
                }
            }
            .task {
                if row.chainId == "56" && !row.contractAddress.isEmpty {
                    bscCustodyPct = await BSCChipEngine.shared.queryLiveAlphaCustodyPercent(contract: row.contractAddress)
                }
            }
        }
    }

    private func detailCard<Content: View>(title: String, @ViewBuilder content: () -> Content) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(title)
                .font(.subheadline.bold())
                .foregroundStyle(Theme.emerald)
            content()
        }
        .padding(14)
        .background(Theme.bgCard)
        .overlay(RoundedRectangle(cornerRadius: 14).stroke(Theme.border, lineWidth: 1))
        .clipShape(RoundedRectangle(cornerRadius: 14))
    }

    private func kvRow(_ k: String, _ v: String) -> some View {
        HStack {
            Text(k).font(.caption).foregroundStyle(Theme.textMuted)
            Spacer()
            Text(v).font(.caption.bold()).foregroundStyle(Theme.textMain)
        }
    }
}

func copyStringToClipboard(_ s: String) {
    #if canImport(UIKit)
    UIPasteboard.general.string = s
    #elseif canImport(AppKit)
    NSPasteboard.general.clearContents()
    NSPasteboard.general.setString(s, forType: .string)
    #endif
}
