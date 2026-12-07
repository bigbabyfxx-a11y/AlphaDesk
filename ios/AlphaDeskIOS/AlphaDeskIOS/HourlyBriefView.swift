import SwiftUI
#if canImport(UIKit)
import UIKit
#endif

struct HourlyBriefView: View {
    @ObservedObject var state: AppState
    @Environment(\.openURL) private var openURL
    @State private var minScore = 75.0
    @State private var templateIdx = 0
    @State private var draftText = ""
    @State private var actionNotice = "一键生成过去 1 小时全链甜区战报与高清深色卡片，直接唤起手机 X App 粘贴发推"

    private var featuredRows: [FuturesRow] {
        let sweet = state.futuresRows.filter {
            ($0.stage == .sweet && $0.potentialScore >= Int(minScore))
            || ($0.fundingRatePercent <= -0.15 && $0.potentialScore >= Int(minScore) - 6)
            || (($0.oiChange1hPercent ?? 0) >= 12.0 && $0.potentialScore >= Int(minScore) - 5)
        }
        var card: [FuturesRow] = Array(sweet.prefix(5))
        if card.count < 5 {
            for r in state.futuresRows where r.stage != .trap && !card.contains(r) {
                card.append(r)
                if card.count >= 5 { break }
            }
        }
        if let topTrap = state.futuresRows.filter({ $0.stage == .trap }).max(by: { abs($0.change24hPercent) < abs($1.change24hPercent) }),
           card.count < 6 {
            card.append(topTrap)
        }
        return card
    }

    var body: some View {
        NavigationStack {
            ZStack {
                Theme.bgOuter.ignoresSafeArea()
                ScrollView {
                    VStack(alignment: .leading, spacing: 12) {
                        // Controls
                        VStack(alignment: .leading, spacing: 8) {
                            HStack {
                                Text("入选潜力分 ≥ \(Int(minScore))")
                                    .font(.caption.bold())
                                    .foregroundStyle(Theme.textMain)
                                Slider(value: $minScore, in: 55...90, step: 1)
                                    .tint(Theme.emerald)
                                    .onChange(of: minScore) { _, _ in regenerateDraft() }
                            }
                            Picker("模板", selection: $templateIdx) {
                                Text("中文精炼 (≤280)").tag(0)
                                Text("English").tag(1)
                                Text("蓝标长研报").tag(2)
                            }
                            .pickerStyle(.segmented)
                            .onChange(of: templateIdx) { _, _ in regenerateDraft() }
                        }
                        .padding(12)
                        .background(Theme.bgCard)
                        .clipShape(RoundedRectangle(cornerRadius: 12))

                        // Editable Tweet Text
                        VStack(alignment: .leading, spacing: 6) {
                            HStack {
                                Text("推文文案（可点击微调）")
                                    .font(.caption.bold())
                                    .foregroundStyle(Theme.textMuted)
                                Spacer()
                                let w = Fmt.weightedTweetLength(draftText)
                                Text("X 权重 \(w) / 280")
                                    .font(.caption.bold())
                                    .foregroundStyle((templateIdx == 2 || w <= 280) ? Theme.emerald : Theme.crimson)
                            }
                            TextEditor(text: $draftText)
                                .font(.system(size: 13))
                                .frame(minHeight: 130)
                                .scrollContentBackground(.hidden)
                                .padding(8)
                                .background(Theme.bgElevated)
                                .foregroundStyle(Theme.textMain)
                                .clipShape(RoundedRectangle(cornerRadius: 10))
                        }
                        .padding(12)
                        .background(Theme.bgCard)
                        .clipShape(RoundedRectangle(cornerRadius: 12))

                        // Live Dark Quant Card Preview
                        VStack(alignment: .leading, spacing: 6) {
                            Text("高清深色战报图预览（自动复制到手机剪贴板）")
                                .font(.caption.bold())
                                .foregroundStyle(Theme.textMuted)
                            ShareCardCanvas(totalCount: state.futuresRows.count, rows: featuredRows)
                                .clipShape(RoundedRectangle(cornerRadius: 12))
                                .overlay(RoundedRectangle(cornerRadius: 12).stroke(Theme.border, lineWidth: 1))
                        }

                        // One-Tap Launch X App Button
                        Button {
                            copyCardAndLaunchX()
                        } label: {
                            Label("复制战报图 + 唤起手机 X (推特) 发推", systemImage: "paperplane.fill")
                                .font(.subheadline.bold())
                                .frame(maxWidth: .infinity)
                                .padding(.vertical, 14)
                                .background(Theme.emerald)
                                .foregroundStyle(.white)
                                .clipShape(RoundedRectangle(cornerRadius: 12))
                        }

                        Text(actionNotice)
                            .font(.caption2)
                            .foregroundStyle(Theme.textMuted)
                    }
                    .padding(12)
                }
            }
            .navigationTitle("1h 战报 · 发推")
            #if os(iOS)
            .navigationBarTitleDisplayMode(.inline)
            #endif
            .toolbar {
                ToolbarItem(placement: .automatic) {
                    Button("重新生成") {
                        Task {
                            if state.futuresRows.isEmpty { await state.refreshFutures() }
                            regenerateDraft()
                        }
                    }
                    .foregroundStyle(Theme.emerald)
                }
            }
            .onAppear {
                if draftText.isEmpty { regenerateDraft() }
            }
            .onChange(of: state.futuresRows) { _, _ in
                regenerateDraft()
            }
        }
    }

    private func regenerateDraft() {
        let formatter = DateFormatter()
        formatter.dateFormat = "HH:mm"
        let clock = formatter.string(from: Date())
        let picks = featuredRows.filter { $0.stage != .trap }.prefix(3)
        let trap = featuredRows.first { $0.stage == .trap }

        if templateIdx == 1 {
            var s = "Alpha 1H Perp Radar | \(clock) UTC+8\n"
            for (i, r) in picks.enumerated() {
                let oi = r.oiChange1hPercent.map { String(format: "1hOI %+.0f%% ", $0) } ?? ""
                s += "\(i + 1)) $\(r.alphaSymbol) [\(r.chainName)] \(r.potentialScore)pt | \(oi)FR \(String(format: "%+.2f%%", r.fundingRatePercent))\n"
            }
            if let t = trap { s += "Overheated: $\(t.alphaSymbol) (\(String(format: "%+.0f%%", t.change24hPercent)))\n" }
            s += "#BinanceAlpha #Perps NFA"
            draftText = s
        } else if templateIdx == 2 {
            var s = "◈ AlphaDesk 过去 1 小时全链合约异动战报（\(clock) UTC+8）\n\n"
            for (i, r) in picks.enumerated() {
                s += "\(i + 1). $\(r.alphaSymbol) [\(r.chainName)] · 潜力分 \(r.potentialScore)｜现价 $\(Fmt.price(r.markPrice)) (\(Fmt.pct(r.change24hPercent)))｜费率 \(String(format: "%+.3f%%", r.fundingRatePercent))｜1h OI \(r.oiChange1hPercent.map { Fmt.pct($0, digits: 1) } ?? "—")\n"
            }
            if let t = trap {
                s += "\n⚠️ 防画门警示：$\(t.alphaSymbol) 24h 已涨 \(Fmt.pct(t.change24hPercent))（ADL \(t.adlRisk)）\n"
            }
            s += "\n#BinanceAlpha #Crypto NFA"
            draftText = s
        } else {
            var s = "◈ Alpha 1H合约异动｜\(clock)\n"
            for (i, r) in picks.prefix(3).enumerated() {
                let oi = r.oiChange1hPercent.map { String(format: "1hOI %+.0f%% ", $0) } ?? ""
                s += "\(i + 1). $\(r.alphaSymbol) [\(r.chainName)] \(r.potentialScore)分｜\(oi)费率\(String(format: "%+.2f%%", r.fundingRatePercent))\n"
            }
            if let t = trap, t.change24hPercent >= 35 {
                s += "防画门: $\(t.alphaSymbol) (\(String(format: "%+.0f%%", t.change24hPercent)))\n"
            }
            s += "#BinanceAlpha #Crypto NFA"
            draftText = s
        }
    }

    @MainActor
    private func copyCardAndLaunchX() {
        let cardView = ShareCardCanvas(totalCount: state.futuresRows.count, rows: featuredRows)
            .frame(width: 600, height: 360)
        let renderer = ImageRenderer(content: cardView)
        renderer.scale = 2.0 // Exports crisp 1200x720 Retina image!
        #if canImport(UIKit)
        if let uiImage = renderer.uiImage {
            UIPasteboard.general.image = uiImage
        }
        #endif

        let encoded = draftText.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) ?? ""
        #if canImport(UIKit)
        if let appUrl = URL(string: "twitter://post?message=\(encoded)"),
           UIApplication.shared.canOpenURL(appUrl) {
            actionNotice = "已复制高清战报图到剪贴板并打开 X App：长按输入框点「粘贴」即可附图发送！"
            openURL(appUrl)
            return
        }
        #endif
        if let webUrl = URL(string: "https://x.com/intent/tweet?text=\(encoded)") {
            actionNotice = "已复制高清战报图到剪贴板并打开网页版 X：粘贴图片即可发送！"
            openURL(webUrl)
        }
    }
}

struct ShareCardCanvas: View {
    let totalCount: Int
    let rows: [FuturesRow]

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack {
                HStack(spacing: 6) {
                    Image(systemName: "diamond.fill")
                        .foregroundStyle(Theme.emerald)
                        .font(.caption)
                    Text("AlphaDesk 全链合约 1H 异动战报")
                        .font(.system(size: 14, weight: .bold))
                        .foregroundStyle(Theme.textMain)
                }
                Spacer()
                Text("全链 \(totalCount) 标的")
                    .font(.system(size: 10, weight: .semibold))
                    .foregroundStyle(Theme.textMuted)
            }

            Divider().overlay(Theme.border)

            ForEach(rows.prefix(5)) { r in
                HStack(spacing: 8) {
                    VStack(alignment: .leading, spacing: 2) {
                        HStack(spacing: 4) {
                            Text("$\(r.alphaSymbol)")
                                .font(.system(size: 12, weight: .bold))
                                .foregroundStyle(Theme.textMain)
                            Text(r.chainName)
                                .font(.system(size: 9, weight: .bold))
                                .padding(.horizontal, 4)
                                .padding(.vertical, 1)
                                .background(Theme.bgElevated)
                                .foregroundStyle(Theme.textMuted)
                                .clipShape(RoundedRectangle(cornerRadius: 4))
                        }
                        Text("$\(Fmt.price(r.markPrice)) (\(Fmt.pct(r.change24hPercent)))")
                            .font(.system(size: 10, weight: .semibold))
                            .foregroundStyle(r.change24hPercent >= 0 ? Theme.emerald : Theme.crimson)
                    }
                    .frame(width: 125, alignment: .leading)

                    VStack(alignment: .trailing, spacing: 2) {
                        Text(String(format: "%+.3f%%", r.fundingRatePercent))
                            .font(.system(size: 11, weight: .bold))
                            .foregroundStyle(r.fundingRatePercent <= -0.05 ? Theme.emerald : Theme.textMain)
                        Text(r.oiChange1hPercent.map { String(format: "1h OI %+.0f%%", $0) } ?? "OI —")
                            .font(.system(size: 9, weight: .semibold))
                            .foregroundStyle(Theme.textMuted)
                    }
                    .frame(width: 82, alignment: .trailing)

                    HStack(spacing: 4) {
                        ForEach(r.tags.prefix(2)) { p in
                            Text(p.text)
                                .font(.system(size: 9, weight: .bold))
                                .padding(.horizontal, 5)
                                .padding(.vertical, 2)
                                .background(p.tone.fill)
                                .foregroundStyle(p.tone.foreground)
                                .clipShape(RoundedRectangle(cornerRadius: 4))
                        }
                    }
                    Spacer()

                    Text("\(r.potentialScore)")
                        .font(.system(size: 14, weight: .heavy))
                        .foregroundStyle(r.stage.color)
                }
                .padding(.vertical, 2)
            }

            HStack {
                Text("◈ AlphaDesk Mobile  ·  Perp OI / Funding Squeeze / BSC 0x73d8")
                    .font(.system(size: 9))
                    .foregroundStyle(Theme.textMuted)
                Spacer()
                Text("NFA")
                    .font(.system(size: 9, weight: .bold))
                    .foregroundStyle(Theme.textMuted)
            }
        }
        .padding(12)
        .background(Color(red: 0.07, green: 0.09, blue: 0.12))
    }
}
