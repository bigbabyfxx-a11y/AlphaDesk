import SwiftUI

struct BSCChipView: View {
    @ObservedObject var state: AppState
    @State private var summaries: [BSCChipSummary] = []
    @State private var isScanning = false
    @State private var newAddrInput = ""
    @State private var statusText = "自动扫描自选或热门 BSC Alpha 项目的 0x73d8 币安站内总仓占比与真实野生大户控盘度"
    @State private var selectedChip: BSCChipSummary? = nil

    var body: some View {
        NavigationStack {
            ZStack {
                Theme.bgOuter.ignoresSafeArea()
                VStack(spacing: 10) {
                    // Add custom 0x contract bar
                    HStack(spacing: 8) {
                        TextField("输入 BSC 0x 合约地址加入追踪", text: $newAddrInput)
                            .font(.caption)
                            .padding(.horizontal, 10)
                            .padding(.vertical, 8)
                            .background(Theme.bgCard)
                            .foregroundStyle(Theme.textMain)
                            .overlay(RoundedRectangle(cornerRadius: 10).stroke(Theme.border, lineWidth: 1))
                            .clipShape(RoundedRectangle(cornerRadius: 10))
                        Button {
                            let clean = newAddrInput.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
                            if clean.hasPrefix("0x") && clean.count == 42 {
                                state.toggleStarBsc(clean)
                                newAddrInput = ""
                                Task { await scanPriorityChips() }
                            } else {
                                statusText = "请输入 0x 开头的 42 位有效 BSC 合约地址"
                            }
                        } label: {
                            Text("添加")
                                .font(.caption.bold())
                                .padding(.horizontal, 12)
                                .padding(.vertical, 8)
                                .background(Theme.emerald)
                                .foregroundStyle(.white)
                                .clipShape(RoundedRectangle(cornerRadius: 10))
                        }
                    }
                    .padding(.horizontal, 12)
                    .padding(.top, 4)

                    Text(statusText)
                        .font(.caption2)
                        .foregroundStyle(Theme.textMuted)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .padding(.horizontal, 14)

                    if summaries.isEmpty && isScanning {
                        Spacer()
                        ProgressView("正在通过 BSC 节点与 GoPlus 穿透筹码结构…")
                            .tint(Theme.emerald)
                            .foregroundStyle(Theme.textMuted)
                        Spacer()
                    } else {
                        ScrollView {
                            LazyVStack(spacing: 10) {
                                ForEach(summaries) { item in
                                    ChipSummaryCard(item: item)
                                        .onTapGesture { selectedChip = item }
                                }
                            }
                            .padding(.horizontal, 12)
                            .padding(.bottom, 20)
                        }
                        .refreshable {
                            await scanPriorityChips()
                        }
                    }
                }
            }
            .navigationTitle("BSC 站内流向与筹码")
            #if os(iOS)
            .navigationBarTitleDisplayMode(.inline)
            #endif
            .toolbar {
                ToolbarItem(placement: .automatic) {
                    Button {
                        Task { await scanPriorityChips() }
                    } label: {
                        if isScanning {
                            ProgressView().tint(Theme.emerald)
                        } else {
                            Image(systemName: "arrow.clockwise")
                                .foregroundStyle(Theme.emerald)
                        }
                    }
                }
            }
            .sheet(item: $selectedChip) { chip in
                ChipHoldersSheet(chip: chip, state: state)
            }
            .task {
                if summaries.isEmpty {
                    await scanPriorityChips()
                }
            }
        }
    }

    private func scanPriorityChips() async {
        guard !isScanning else { return }
        isScanning = true
        statusText = "正在链上读取 0x73d8 币安Alpha总仓占比并剥离 V4 金库与热钱包…"

        var targets: [(addr: String, sym: String, name: String, price: Double, chg: Double)] = []
        let bscFutures = state.futuresRows.filter { $0.chainId == "56" && $0.contractAddress.count == 42 }
        var mapByAddr: [String: FuturesRow] = [:]
        for r in bscFutures { mapByAddr[r.contractAddress.lowercased()] = r }

        for addr in state.starredBscAddresses.sorted() {
            if let r = mapByAddr[addr] {
                targets.append((addr, r.alphaSymbol, r.alphaName, r.alphaSpotPrice, r.change24hPercent))
            } else {
                targets.append((addr, "", "", 0, 0))
            }
        }
        if targets.count < 8 {
            for r in bscFutures where !state.starredBscAddresses.contains(r.contractAddress.lowercased()) {
                targets.append((r.contractAddress.lowercased(), r.alphaSymbol, r.alphaName, r.alphaSpotPrice, r.change24hPercent))
                if targets.count >= 8 { break }
            }
        }

        var loaded: [BSCChipSummary] = []
        for t in targets {
            if let s = try? await BSCChipEngine.shared.inspectToken(
                contract: t.addr, fallbackSymbol: t.sym, fallbackName: t.name, priceUsd: t.price, change24h: t.chg
            ) {
                loaded.append(s)
            }
        }
        loaded.sort { $0.binanceAlphaPercent > $1.binanceAlphaPercent }
        summaries = loaded
        statusText = "已完成 \(loaded.count) 个 BSC 项目的 0x73d8 站内总仓与外部大户穿透（点击卡片查看前 10 持仓标签）"
        isScanning = false
    }
}

private struct ChipSummaryCard: View {
    let item: BSCChipSummary

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack {
                HStack(spacing: 6) {
                    Text("$\(item.symbol)")
                        .font(.system(size: 16, weight: .bold))
                        .foregroundStyle(Theme.textMain)
                    Text(Fmt.shortAddr(item.contractAddress))
                        .font(.caption2)
                        .foregroundStyle(Theme.textMuted)
                }
                Spacer()
                if item.isHoneypot {
                    Text("❗蜜罐高危")
                        .font(.caption2.bold())
                        .foregroundStyle(Theme.crimson)
                } else if item.sellTaxPercent >= 5 {
                    Text(String(format: "⚠ 卖税 %.0f%%", item.sellTaxPercent))
                        .font(.caption2.bold())
                        .foregroundStyle(Theme.amber)
                } else {
                    Text("✓ 0税正常")
                        .font(.caption2.bold())
                        .foregroundStyle(Theme.emerald)
                }
            }

            HStack {
                statCol("币安Alpha仓(0x73d8)",
                        String(format: "%.2f%%", item.binanceAlphaPercent),
                        item.binanceAlphaPercent >= 25 ? Theme.emerald : Theme.textMain)
                Spacer()
                statCol("较上次变动",
                        abs(item.binanceAlphaDelta) < 0.005 ? "0.00%" : String(format: "%+.2f%%", item.binanceAlphaDelta),
                        item.binanceAlphaDelta > 0.01 ? Theme.emerald : (item.binanceAlphaDelta < -0.01 ? Theme.crimson : Theme.textMuted))
                Spacer()
                statCol("真实外部前10",
                        String(format: "%.2f%%", item.realWhaleTop10Percent),
                        item.realWhaleTop10Percent >= 55 ? Theme.amber : Theme.textMain)
                Spacer()
                statCol("持有人数",
                        item.holderCount > 0 ? "\(item.holderCount)" : "—",
                        Theme.textMain)
            }
        }
        .padding(12)
        .background(Theme.bgCard)
        .overlay(RoundedRectangle(cornerRadius: 14).stroke(Theme.border, lineWidth: 1))
        .clipShape(RoundedRectangle(cornerRadius: 14))
    }

    private func statCol(_ title: String, _ val: String, _ color: Color) -> some View {
        VStack(alignment: .leading, spacing: 2) {
            Text(title).font(.system(size: 10)).foregroundStyle(Theme.textMuted)
            Text(val).font(.system(size: 13, weight: .bold)).foregroundStyle(color)
        }
    }
}

private struct ChipHoldersSheet: View {
    let chip: BSCChipSummary
    @ObservedObject var state: AppState
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            ZStack {
                Theme.bgOuter.ignoresSafeArea()
                ScrollView {
                    VStack(alignment: .leading, spacing: 10) {
                        HStack {
                            Text("$\(chip.symbol) · 前 10 持仓实体穿透")
                                .font(.headline)
                                .foregroundStyle(Theme.textMain)
                            Spacer()
                            let starred = state.starredBscAddresses.contains(chip.contractAddress)
                            Button {
                                state.toggleStarBsc(chip.contractAddress)
                            } label: {
                                Text(starred ? "★ 取消自选" : "☆ 加入自选")
                                    .font(.caption.bold())
                                    .foregroundStyle(Theme.amber)
                            }
                        }
                        Text("已自动识别并剥离 0x73d8 币安Alpha总仓、PancakeV4/UniV4 金库与二线交易所热钱包")
                            .font(.caption2)
                            .foregroundStyle(Theme.textMuted)

                        ForEach(Array(chip.holders.enumerated()), id: \.element.id) { idx, h in
                            HStack {
                                Text("#\(idx + 1)")
                                    .font(.caption.bold())
                                    .foregroundStyle(Theme.textMuted)
                                    .frame(width: 28, alignment: .leading)
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(Fmt.shortAddr(h.address))
                                        .font(.caption.monospaced())
                                        .foregroundStyle(Theme.textMain)
                                    if !h.entityLabel.isEmpty {
                                        Text("[\(h.entityLabel)]")
                                            .font(.caption2.bold())
                                            .foregroundStyle(h.isExcludedCustodyOrPool ? Theme.emerald : Theme.amber)
                                    }
                                }
                                Spacer()
                                Text(String(format: "%.2f%%", h.percent))
                                    .font(.subheadline.bold())
                                    .foregroundStyle(h.isExcludedCustodyOrPool ? Theme.textMuted : Theme.textMain)
                            }
                            .padding(10)
                            .background(Theme.bgCard)
                            .clipShape(RoundedRectangle(cornerRadius: 10))
                        }
                    }
                    .padding(14)
                }
            }
            .navigationTitle(chip.symbol)
            #if os(iOS)
            .navigationBarTitleDisplayMode(.inline)
            #endif
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button("完成") { dismiss() }
                }
            }
        }
    }
}
