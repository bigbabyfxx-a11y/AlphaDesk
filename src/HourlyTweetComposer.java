import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Past-1-Hour Alpha Perpetual Futures & On-Chain Anomaly Summary Composer +
 * 1200x675 HD Dark-Mode Quant Card Renderer (v5.2.0).
 */
final class HourlyTweetComposer {
    static final int CARD_W = 1200;
    static final int CARD_H = 675;
    private static final DateTimeFormatter HOUR_FMT = DateTimeFormatter.ofPattern("MM-dd HH:mm");
    private static final DateTimeFormatter SHORT_TIME = DateTimeFormatter.ofPattern("HH:mm");
    private static final long COOLDOWN_MS = 4L * 3600_000L; // 4h anti-repeat window

    record ComposeOptions(
        int minScore,
        int templateStyle,   // 0=中文精炼(≤280权重), 1=English(≤280), 2=X蓝标深度长文
        boolean skipIfCalm
    ) {}

    record ComposedDraft(
        boolean qualifiedForAutoPost,
        String skipReason,
        String headlineSymbols,
        String tweetText,
        int weightedLength,
        BufferedImage cardImage,
        byte[] cardPngBytes,
        List<AlphaFuturesMonitor.FuturesRow> featuredRows
    ) {}

    private record CooldownEntry(int score, long postedAtMs) {}
    private final Map<String, CooldownEntry> postedCooldowns = new ConcurrentHashMap<>();

    void markPublished(List<AlphaFuturesMonitor.FuturesRow> rows) {
        long now = System.currentTimeMillis();
        postedCooldowns.entrySet().removeIf(e -> now - e.getValue().postedAtMs() > COOLDOWN_MS);
        if (rows == null) return;
        for (int i = 0; i < Math.min(2, rows.size()); i++) {
            AlphaFuturesMonitor.FuturesRow r = rows.get(i);
            if (!"TRAP".equals(r.stage())) {
                postedCooldowns.put(r.perpSymbol(), new CooldownEntry(r.potentialScore(), now));
            }
        }
    }

    ComposedDraft compose(
        List<AlphaFuturesMonitor.FuturesRow> allRows,
        List<PositionAnomalyMonitor.AnomalyEvent> recentOnChain1h,
        ComposeOptions opts
    ) throws Exception {
        long now = System.currentTimeMillis();
        postedCooldowns.entrySet().removeIf(e -> now - e.getValue().postedAtMs() > COOLDOWN_MS);

        List<AlphaFuturesMonitor.FuturesRow> safeRows = allRows == null ? List.of() : allRows;
        List<PositionAnomalyMonitor.AnomalyEvent> onChain = recentOnChain1h == null ? List.of() : recentOnChain1h;

        // 1. Identify bullish sweet-spot & strong 1h impulse setups (excluding already-cooled-down repeats unless surging)
        List<AlphaFuturesMonitor.FuturesRow> freshBullish = new ArrayList<>();
        List<AlphaFuturesMonitor.FuturesRow> allBullish = new ArrayList<>();
        AlphaFuturesMonitor.FuturesRow topTrap = null;

        for (AlphaFuturesMonitor.FuturesRow r : safeRows) {
            if ("TRAP".equals(r.stage())) {
                if (topTrap == null || Math.abs(r.change24hPercent()) > Math.abs(topTrap.change24hPercent())) {
                    topTrap = r;
                }
                continue;
            }
            if ("BEAR".equals(r.stage())) continue;

            boolean meetsScore = "SWEET".equals(r.stage()) && r.potentialScore() >= opts.minScore();
            boolean extremeSqueeze = r.fundingRatePercent() <= -0.15 && r.potentialScore() >= Math.max(60, opts.minScore() - 6);
            boolean strong1hOi = Double.isFinite(r.oiChange1hPercent()) && r.oiChange1hPercent() >= 12.0
                && r.change24hPercent() > -3.0 && r.potentialScore() >= Math.max(62, opts.minScore() - 5);

            if (meetsScore || extremeSqueeze || strong1hOi) {
                allBullish.add(r);
                CooldownEntry prev = postedCooldowns.get(r.perpSymbol());
                boolean cooledDown = prev != null
                    && (now - prev.postedAtMs() < COOLDOWN_MS)
                    && (r.potentialScore() < prev.score() + 4)
                    && !(Double.isFinite(r.oiChange1hPercent()) && r.oiChange1hPercent() >= 10.0);
                if (!cooledDown) {
                    freshBullish.add(r);
                }
            }
        }

        List<PositionAnomalyMonitor.AnomalyEvent> bullishOnChain = onChain.stream()
            .filter(ev -> ev.category().contains("抢筹净流入") || ev.category().contains("共振买入") || ev.category().contains("大户加仓"))
            .toList();

        boolean qualified = !freshBullish.isEmpty() || !bullishOnChain.isEmpty();
        String skipReason = "";
        if (!qualified && opts.skipIfCalm()) {
            skipReason = allBullish.isEmpty()
                ? "过去 1 小时无达到阈值（潜力分≥" + opts.minScore() + " / 强负费率轧空 / 1h OI 突增）的标的"
                : "达标标的在最近 4 小时内已推送过且未出现新一轮 1h OI 加速";
        } else {
            qualified = true;
        }

        // 2. Build Top 6 card display list (up to 5 top bullish/active + 1 top TRAP warning if available)
        List<AlphaFuturesMonitor.FuturesRow> cardRows = new ArrayList<>();
        List<AlphaFuturesMonitor.FuturesRow> primaryPicks = !freshBullish.isEmpty() ? freshBullish : allBullish;
        for (AlphaFuturesMonitor.FuturesRow r : primaryPicks) {
            if (cardRows.size() >= 5) break;
            cardRows.add(r);
        }
        if (cardRows.size() < 5) {
            for (AlphaFuturesMonitor.FuturesRow r : safeRows) {
                if (cardRows.size() >= 5) break;
                if (!"TRAP".equals(r.stage()) && !cardRows.contains(r)) cardRows.add(r);
            }
        }
        if (topTrap != null && cardRows.size() < 6 && !cardRows.contains(topTrap)) {
            cardRows.add(topTrap);
        } else if (cardRows.size() < 6) {
            for (AlphaFuturesMonitor.FuturesRow r : safeRows) {
                if (cardRows.size() >= 6) break;
                if (!cardRows.contains(r)) cardRows.add(r);
            }
        }

        List<AlphaFuturesMonitor.FuturesRow> topPicksForText = !primaryPicks.isEmpty()
            ? primaryPicks.subList(0, Math.min(3, primaryPicks.size()))
            : cardRows.subList(0, Math.min(2, cardRows.size()));

        String headlineSyms = topPicksForText.stream()
            .map(r -> "$" + r.alphaSymbol())
            .reduce((a, b) -> a + " " + b)
            .orElse("观望");

        // 3. Build Tweet Text according to selected style
        String nowClock = LocalDateTime.now().format(SHORT_TIME);
        String tweetText = switch (opts.templateStyle()) {
            case 1 -> buildEnglishCompact(safeRows, topPicksForText, topTrap, bullishOnChain, nowClock);
            case 2 -> buildLongformChinese(safeRows, topPicksForText, topTrap, bullishOnChain, nowClock);
            default -> buildChineseCompact(safeRows, topPicksForText, topTrap, bullishOnChain, nowClock);
        };

        int wLen = TwitterPublisher.weightedLength(tweetText);

        // 4. Render 1200x675 HD Dark-Mode Quant Summary Card
        BufferedImage cardImg = renderDarkRankCard(safeRows, cardRows, bullishOnChain.size());
        ByteArrayOutputStream pngOut = new ByteArrayOutputStream(65536);
        ImageIO.write(cardImg, "png", pngOut);

        return new ComposedDraft(
            qualified,
            skipReason,
            headlineSyms,
            tweetText,
            wLen,
            cardImg,
            pngOut.toByteArray(),
            cardRows
        );
    }

    private static String buildChineseCompact(
        List<AlphaFuturesMonitor.FuturesRow> universe,
        List<AlphaFuturesMonitor.FuturesRow> picks,
        AlphaFuturesMonitor.FuturesRow trap,
        List<PositionAnomalyMonitor.AnomalyEvent> bullishOnChain,
        String clock
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append("◈ Alpha 1H合约异动｜").append(clock).append('\n');
        if (picks.isEmpty()) {
            sb.append("过去1h全链").append(universe.size()).append("个合约整体震荡蓄势，暂无超阈值起爆信号，建议观望。\n");
        } else {
            for (int i = 0; i < Math.min(2, picks.size()); i++) {
                AlphaFuturesMonitor.FuturesRow r = picks.get(i);
                sb.append(i + 1).append(". $").append(r.alphaSymbol())
                    .append(" [").append(shortChain(r.chainName())).append("] ")
                    .append(r.potentialScore()).append("分｜");
                sb.append(compactHighlightMetric(r, false)).append('\n');
            }
            if (picks.size() >= 3) {
                AlphaFuturesMonitor.FuturesRow r3 = picks.get(2);
                sb.append("3. $").append(r3.alphaSymbol()).append(' ')
                    .append(r3.potentialScore()).append("分｜")
                    .append(compactHighlightMetric(r3, false)).append('\n');
            }
        }
        if (!bullishOnChain.isEmpty()) {
            PositionAnomalyMonitor.AnomalyEvent ev = bullishOnChain.get(0);
            sb.append("链上: $").append(ev.symbol()).append(' ').append(ev.category()).append('\n');
        } else if (trap != null && trap.change24hPercent() >= 35.0) {
            sb.append("防画门: $").append(trap.alphaSymbol())
                .append(String.format(Locale.ROOT, " (%+.0f%%)\n", trap.change24hPercent()));
        }
        sb.append("#BinanceAlpha #Crypto NFA");
        return TwitterPublisher.fitToWeight(sb.toString(), 276);
    }

    private static String buildEnglishCompact(
        List<AlphaFuturesMonitor.FuturesRow> universe,
        List<AlphaFuturesMonitor.FuturesRow> picks,
        AlphaFuturesMonitor.FuturesRow trap,
        List<PositionAnomalyMonitor.AnomalyEvent> bullishOnChain,
        String clock
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append("Alpha 1H Perp Radar | ").append(clock).append(" UTC+8\n");
        if (picks.isEmpty()) {
            sb.append("Scanned ").append(universe.size()).append(" Alpha perps: market consolidating, no high-conviction squeeze setup in the past 1h.\n");
        } else {
            for (int i = 0; i < Math.min(3, picks.size()); i++) {
                AlphaFuturesMonitor.FuturesRow r = picks.get(i);
                sb.append(i + 1).append(") $").append(r.alphaSymbol())
                    .append(" [").append(shortChain(r.chainName())).append("] Score ")
                    .append(r.potentialScore()).append(" | ")
                    .append(compactHighlightMetric(r, true)).append('\n');
            }
        }
        if (trap != null && trap.change24hPercent() >= 35.0) {
            sb.append("Overheated Watch: $").append(trap.alphaSymbol())
                .append(String.format(Locale.ROOT, " (%+.0f%%)\n", trap.change24hPercent()));
        }
        sb.append("#BinanceAlpha #Perps NFA");
        return TwitterPublisher.fitToWeight(sb.toString(), 276);
    }

    private static String buildLongformChinese(
        List<AlphaFuturesMonitor.FuturesRow> universe,
        List<AlphaFuturesMonitor.FuturesRow> picks,
        AlphaFuturesMonitor.FuturesRow trap,
        List<PositionAnomalyMonitor.AnomalyEvent> bullishOnChain,
        String clock
    ) {
        long sweetCnt = universe.stream().filter(r -> "SWEET".equals(r.stage())).count();
        long squeezeCnt = universe.stream().filter(r -> r.fundingRatePercent() <= -0.10).count();

        StringBuilder sb = new StringBuilder();
        sb.append("◈ AlphaDesk 过去 1 小时全链合约 & 链上异动研报（").append(clock).append(" UTC+8）\n\n");
        sb.append(String.format(Locale.ROOT, "全链扫描 %d 个币安 Alpha 永续合约：当前处于「起爆甜区」%d 个，极负费率逼空 %d 个。\n\n",
            universe.size(), sweetCnt, squeezeCnt));

        sb.append("【重点异动与轧空关注】\n");
        for (int i = 0; i < picks.size(); i++) {
            AlphaFuturesMonitor.FuturesRow r = picks.get(i);
            sb.append(String.format(Locale.ROOT,
                "%d. $%s [%s] · 潜力分 %d｜现价 $%s (%s)｜7日量比 %s｜费率 %+.3f%%(%dh)｜1h OI %s / 24h OI %s｜%s\n",
                i + 1, r.alphaSymbol(), r.chainName(), r.potentialScore(),
                AlphaMonitor.futuresPriceText(r.markPrice()),
                AlphaMonitor.percentText(r.change24hPercent()),
                Double.isFinite(r.volumeRatio7d()) ? String.format(Locale.ROOT, "%.1fx", r.volumeRatio7d()) : "—",
                r.fundingRatePercent(), r.fundingIntervalHours(),
                Double.isFinite(r.oiChange1hPercent()) ? AlphaMonitor.percentText(r.oiChange1hPercent()) : "—",
                Double.isFinite(r.oiChange24hPercent()) ? AlphaMonitor.percentText(r.oiChange24hPercent()) : "—",
                r.quadrantLabel()));
        }

        if (!bullishOnChain.isEmpty()) {
            sb.append("\n【BSC 链上站内流向 / 聪明钱共振】\n");
            for (int i = 0; i < Math.min(2, bullishOnChain.size()); i++) {
                PositionAnomalyMonitor.AnomalyEvent ev = bullishOnChain.get(i);
                sb.append("• $").append(ev.symbol()).append(" · ").append(ev.category())
                    .append("（").append(ev.magnitude()).append("）\n");
            }
        }
        if (trap != null) {
            sb.append(String.format(Locale.ROOT,
                "\n【追高/画门风险警示】\n• $%s [%s] 24h 已涨 %s（ADL风险：%s），切忌高位盲目追多。\n",
                trap.alphaSymbol(), trap.chainName(),
                AlphaMonitor.percentText(trap.change24hPercent()), trap.adlRisk()));
        }
        sb.append("\n#BinanceAlpha #CryptoQuant 数据仅供量化参考，非投资建议 (NFA)");
        return sb.toString();
    }

    private static String compactHighlightMetric(AlphaFuturesMonitor.FuturesRow r, boolean en) {
        List<String> parts = new ArrayList<>();
        if (Double.isFinite(r.oiChange1hPercent()) && Math.abs(r.oiChange1hPercent()) >= 6.0) {
            parts.add(String.format(Locale.ROOT, "1hOI %+.0f%%", r.oiChange1hPercent()));
        } else if (Double.isFinite(r.oiChange24hPercent()) && r.oiChange24hPercent() >= 25.0) {
            parts.add(String.format(Locale.ROOT, "OI %+.0f%%", r.oiChange24hPercent()));
        }
        if (r.fundingRatePercent() <= -0.06) {
            parts.add(String.format(Locale.ROOT, (en ? "FR %+.2f%%" : "费率%+.2f%%"), r.fundingRatePercent()));
        }
        if (Double.isFinite(r.volumeRatio7d()) && r.volumeRatio7d() >= 2.5 && parts.size() < 2) {
            parts.add(String.format(Locale.ROOT, (en ? "Vol %.1fx" : "量%.1fx"), r.volumeRatio7d()));
        }
        if (parts.isEmpty()) {
            parts.add(String.format(Locale.ROOT, "24h %+.1f%%", r.change24hPercent()));
        }
        return String.join(" ", parts);
    }

    private static String shortChain(String chain) {
        return switch (chain) {
            case "Ethereum" -> "ETH";
            case "Solana" -> "SOL";
            case "Arbitrum" -> "ARB";
            default -> chain;
        };
    }

    /**
     * Renders a sleek 1200x675 dark-theme institutional quant ranking card PNG.
     */
    static BufferedImage renderDarkRankCard(
        List<AlphaFuturesMonitor.FuturesRow> universe,
        List<AlphaFuturesMonitor.FuturesRow> rows,
        int onChainEvents1h
    ) {
        BufferedImage img = new BufferedImage(CARD_W, CARD_H, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);

        String fontName = AlphaMonitor.UI_FONT_NAME;
        Color bgOuter = new Color(11, 14, 19);
        Color bgCard = new Color(18, 23, 31);
        Color borderLine = new Color(38, 46, 59);
        Color textPrimary = new Color(240, 244, 248);
        Color textMuted = new Color(138, 149, 165);
        Color emerald = new Color(22, 199, 132);
        Color amber = new Color(243, 168, 51);
        Color crimson = new Color(238, 78, 92);
        Color violet = new Color(163, 113, 247);

        g.setColor(bgOuter);
        g.fillRect(0, 0, CARD_W, CARD_H);

        // Outer rounded frame
        g.setColor(bgCard);
        g.fillRoundRect(20, 18, CARD_W - 40, CARD_H - 36, 20, 20);
        g.setColor(borderLine);
        g.drawRoundRect(20, 18, CARD_W - 40, CARD_H - 36, 20, 20);

        // Header
        g.setColor(emerald);
        g.fillPolygon(new int[]{48, 58, 48, 38}, new int[]{44, 54, 64, 54}, 4);
        g.setFont(new Font(fontName, Font.BOLD, 22));
        g.setColor(textPrimary);
        String title = "币安 Alpha 全链合约 1H 异动监控战报";
        g.drawString(title, 68, 62);

        int badgeX = 68 + g.getFontMetrics().stringWidth(title) + 14;
        String stamp = "全链 " + universe.size() + " 条 · " + LocalDateTime.now().format(HOUR_FMT) + " UTC+8";
        g.setFont(new Font(fontName, Font.BOLD, 13));
        int badgeW = g.getFontMetrics().stringWidth(stamp) + 22;
        g.setColor(new Color(28, 36, 48));
        g.fillRoundRect(badgeX, 43, badgeW, 26, 13, 13);
        g.setColor(textMuted);
        g.drawString(stamp, badgeX + 11, 61);

        // Legend on top-right
        int lx = CARD_W - 350;
        drawLegendDot(g, fontName, lx, 56, emerald, "起爆甜区");
        drawLegendDot(g, fontName, lx + 102, 56, amber, "强异动");
        drawLegendDot(g, fontName, lx + 188, 56, crimson, "追高/画门警戒");

        // 4 KPI Strip Tiles
        long sweetCount = universe.stream().filter(r -> "SWEET".equals(r.stage())).count();
        long negFundCount = universe.stream().filter(r -> r.fundingRatePercent() <= -0.10).count();
        double minFund = universe.stream().mapToDouble(AlphaFuturesMonitor.FuturesRow::fundingRatePercent).min().orElse(0.0);
        AlphaFuturesMonitor.FuturesRow best1hOi = universe.stream()
            .filter(r -> Double.isFinite(r.oiChange1hPercent()))
            .max(Comparator.comparingDouble(AlphaFuturesMonitor.FuturesRow::oiChange1hPercent))
            .orElse(null);
        AlphaFuturesMonitor.FuturesRow bestVol = universe.stream()
            .filter(r -> Double.isFinite(r.volumeRatio7d()))
            .max(Comparator.comparingDouble(AlphaFuturesMonitor.FuturesRow::volumeRatio7d))
            .orElse(null);

        int tileY = 84, tileH = 60, tileGap = 14;
        int tileW = (CARD_W - 88 - tileGap * 3) / 4;
        drawKpiTile(g, fontName, 44, tileY, tileW, tileH, "1H 起爆甜区标的",
            sweetCount + " 个", "未过热 + 放量增仓/轧空", emerald);
        drawKpiTile(g, fontName, 44 + (tileW + tileGap), tileY, tileW, tileH, "极负费率逼空 (≤-0.1%)",
            negFundCount + " 个", String.format(Locale.ROOT, "最深费率 %+.3f%%", minFund), new Color(56, 189, 248));
        drawKpiTile(g, fontName, 44 + (tileW + tileGap) * 2, tileY, tileW, tileH, "1H 最强持仓突增 (OI)",
            best1hOi != null ? "$" + best1hOi.alphaSymbol() + String.format(Locale.ROOT, " %+.1f%%", best1hOi.oiChange1hPercent()) : "—",
            best1hOi != null ? best1hOi.chainName() + " · " + best1hOi.quadrantLabel() : "等待穿透", emerald);
        drawKpiTile(g, fontName, 44 + (tileW + tileGap) * 3, tileY, tileW, tileH,
            onChainEvents1h > 0 ? "1H BSC 站内/聪明钱异动" : "全市场最高 7日量比",
            onChainEvents1h > 0 ? onChainEvents1h + " 条抢筹共振"
                : (bestVol != null ? "$" + bestVol.alphaSymbol() + String.format(Locale.ROOT, " %.1fx", bestVol.volumeRatio7d()) : "—"),
            "AlphaDesk 跨市场联动核验", amber);

        // Table Header
        int tableTop = 160;
        g.setColor(new Color(24, 30, 40));
        g.fillRect(36, tableTop, CARD_W - 72, 34);
        g.setFont(new Font(fontName, Font.BOLD, 13));
        g.setColor(textMuted);
        int[] colX = {48, 255, 395, 535, 650, 815, 1025, 1085};
        g.drawString("标的 / 公链", colX[0], tableTop + 22);
        drawRight(g, "最新价 / 24H", colX[1] + 110, tableTop + 22);
        drawRight(g, "市值 / 24H量", colX[2] + 115, tableTop + 22);
        drawRight(g, "量能异动", colX[3] + 85, tableTop + 22);
        drawRight(g, "费率 / 1h·24h OI", colX[4] + 135, tableTop + 22);
        g.drawString("异动信号标签", colX[5], tableTop + 22);
        g.drawString("ADL", colX[6], tableTop + 22);
        drawRight(g, "上涨潜力分", CARD_W - 48, tableTop + 22);

        // Table Rows (up to 6 rows, 68px each)
        int rowY = tableTop + 36;
        int rowH = 68;
        int count = Math.min(6, rows.size());
        if (count == 0) {
            g.setFont(new Font(fontName, Font.PLAIN, 16));
            g.setColor(textMuted);
            g.drawString("暂无合约排行数据，请先刷新全链合约列表。", 48, rowY + 45);
        }
        for (int i = 0; i < count; i++) {
            AlphaFuturesMonitor.FuturesRow r = rows.get(i);
            int y = rowY + i * rowH;
            if (i % 2 == 1) {
                g.setColor(new Color(21, 27, 36));
                g.fillRect(36, y, CARD_W - 72, rowH);
            }
            g.setColor(new Color(31, 39, 50));
            g.drawLine(36, y + rowH - 1, CARD_W - 36, y + rowH - 1);

            // Col 0: Symbol + Chain Pill + Name
            g.setFont(new Font(fontName, Font.BOLD, 16));
            g.setColor(textPrimary);
            String symStr = "$" + r.alphaSymbol();
            g.drawString(symStr, colX[0], y + 28);
            int cpx = colX[0] + g.getFontMetrics().stringWidth(symStr) + 8;
            g.setFont(new Font(fontName, Font.BOLD, 11));
            int cpw = g.getFontMetrics().stringWidth(r.chainName()) + 12;
            g.setColor(new Color(34, 44, 58));
            g.fillRoundRect(cpx, y + 13, cpw, 19, 7, 7);
            g.setColor(new Color(165, 180, 202));
            g.drawString(r.chainName(), cpx + 6, y + 27);

            g.setFont(new Font(fontName, Font.PLAIN, 12));
            g.setColor(!r.listedBinanceSpot() ? emerald : textMuted);
            String subName = r.alphaName().length() > 16 ? r.alphaName().substring(0, 15) + "…" : r.alphaName();
            if (!r.listedBinanceSpot()) subName += " · 纯Alpha";
            g.drawString(subName, colX[0], y + 50);

            // Col 1: Price / 24H%
            g.setFont(new Font(fontName, Font.BOLD, 15));
            g.setColor(textPrimary);
            drawRight(g, "$" + AlphaMonitor.futuresPriceText(r.markPrice()), colX[1] + 110, y + 28);
            g.setFont(new Font(fontName, Font.BOLD, 13));
            g.setColor(r.change24hPercent() >= 0 ? emerald : crimson);
            drawRight(g, AlphaMonitor.percentText(r.change24hPercent()), colX[1] + 110, y + 50);

            // Col 2: MC / Futures Vol
            g.setFont(new Font(fontName, Font.BOLD, 14));
            g.setColor(textPrimary);
            drawRight(g, r.marketCapUsd() > 0 ? "$" + AlphaMonitor.compact(r.marketCapUsd()) : "—", colX[2] + 115, y + 28);
            g.setFont(new Font(fontName, Font.PLAIN, 12));
            g.setColor(textMuted);
            drawRight(g, "量 $" + AlphaMonitor.compact(r.futuresVolume24hUsd()), colX[2] + 115, y + 50);

            // Col 3: 7D Vol Ratio
            g.setFont(new Font(fontName, Font.BOLD, 15));
            boolean hotVol = Double.isFinite(r.volumeRatio7d()) && r.volumeRatio7d() >= 3.0;
            g.setColor(hotVol ? amber : textPrimary);
            drawRight(g, Double.isFinite(r.volumeRatio7d()) ? String.format(Locale.ROOT, "%.1fx", r.volumeRatio7d()) : "—", colX[3] + 85, y + 28);
            g.setFont(new Font(fontName, Font.PLAIN, 12));
            g.setColor(textMuted);
            drawRight(g, "7日量比", colX[3] + 85, y + 50);

            // Col 4: Funding + 1h/24h OI
            g.setFont(new Font(fontName, Font.BOLD, 14));
            g.setColor(r.fundingRatePercent() <= -0.05 ? emerald : (r.fundingRatePercent() >= 0.08 ? crimson : textPrimary));
            String fStr = String.format(Locale.ROOT, "%+.3f%%", r.fundingRatePercent())
                + (r.fundingIntervalHours() < 8 ? "(" + r.fundingIntervalHours() + "h)" : "");
            drawRight(g, fStr, colX[4] + 135, y + 28);

            g.setFont(new Font(fontName, Font.BOLD, 12));
            String oiLine = Double.isFinite(r.oiChange1hPercent())
                ? String.format(Locale.ROOT, "1h %+.0f%% / 24h %s", r.oiChange1hPercent(),
                    Double.isFinite(r.oiChange24hPercent()) ? String.format(Locale.ROOT, "%+.0f%%", r.oiChange24hPercent()) : "—")
                : (Double.isFinite(r.oiChange24hPercent()) ? String.format(Locale.ROOT, "OI %+.1f%%", r.oiChange24hPercent()) : "OI —");
            g.setColor((Double.isFinite(r.oiChange24hPercent()) && r.oiChange24hPercent() >= 20.0) ? emerald : textMuted);
            drawRight(g, oiLine, colX[4] + 135, y + 50);

            // Col 5: Dark-mode glowing pills
            drawDarkPills(g, fontName, r.tags(), colX[5], y + 11, 200, 52);

            // Col 6: ADL Badge
            drawDarkAdl(g, fontName, r.adlRisk(), colX[6], y + 22);

            // Col 7: Progress bar + Potential Score
            Color scColor = switch (r.stage()) {
                case "SWEET" -> emerald;
                case "STRONG" -> amber;
                case "TRAP" -> crimson;
                case "BEAR" -> violet;
                default -> textMuted;
            };
            int barX = colX[7] - 12, barW = 52, barH = 7, barY = y + 31;
            g.setColor(new Color(36, 45, 58));
            g.fillRoundRect(barX, barY, barW, barH, 7, 7);
            int fillW = (int) Math.round(barW * (Math.max(0, Math.min(100, r.potentialScore())) / 100.0));
            if (fillW > 0) {
                g.setColor(scColor);
                g.fillRoundRect(barX, barY, Math.max(6, fillW), barH, 7, 7);
            }
            g.setFont(new Font(fontName, Font.BOLD, 19));
            g.setColor(scColor);
            drawRight(g, String.valueOf(r.potentialScore()), CARD_W - 48, y + 41);
        }

        // Footer
        g.setFont(new Font(fontName, Font.PLAIN, 12));
        g.setColor(textMuted);
        g.drawString("◈ AlphaDesk Quant Terminal  ·  全链 Alpha × 币安 U本位永续合约 (量比 / 多周期OI / 负费率轧空 / 大户散户多空比 / BSC 0x73d8 站内总仓)", 44, CARD_H - 30);
        drawRight(g, "数据仅供量化参考 · 非投资建议 (NFA)", CARD_W - 44, CARD_H - 30);

        g.dispose();
        return img;
    }

    private static void drawLegendDot(Graphics2D g, String font, int x, int y, Color dot, String label) {
        g.setColor(dot);
        g.fillOval(x, y - 9, 9, 9);
        g.setFont(new Font(font, Font.BOLD, 12));
        g.setColor(new Color(185, 195, 210));
        g.drawString(label, x + 14, y);
    }

    private static void drawKpiTile(Graphics2D g, String font, int x, int y, int w, int h, String label, String val, String sub, Color accent) {
        g.setColor(new Color(23, 29, 39));
        g.fillRoundRect(x, y, w, h, 12, 12);
        g.setColor(new Color(38, 48, 62));
        g.drawRoundRect(x, y, w, h, 12, 12);
        g.setFont(new Font(font, Font.PLAIN, 11));
        g.setColor(new Color(138, 149, 165));
        g.drawString(label, x + 12, y + 19);
        g.setFont(new Font(font, Font.BOLD, 16));
        g.setColor(accent);
        g.drawString(val, x + 12, y + 41);
        g.setFont(new Font(font, Font.PLAIN, 10));
        g.setColor(new Color(115, 126, 142));
        drawRight(g, sub, x + w - 10, y + 53);
    }

    private static void drawDarkPills(Graphics2D g, String font, List<AlphaFuturesMonitor.TagPill> pills, int startX, int startY, int maxW, int maxH) {
        if (pills == null) return;
        g.setFont(new Font(font, Font.BOLD, 11));
        FontMetrics fm = g.getFontMetrics();
        int x = startX, y = startY, ph = 21, gx = 5, gy = 5;
        for (AlphaFuturesMonitor.TagPill p : pills) {
            int pw = fm.stringWidth(p.text()) + 12;
            if (x + pw > startX + maxW && x > startX) {
                x = startX;
                y += ph + gy;
                if (y + ph > startY + maxH) break;
            }
            Color fill, border, fg;
            switch (p.tone()) {
                case "amber" -> { fill = new Color(56, 40, 18); border = new Color(168, 112, 28); fg = new Color(250, 188, 72); }
                case "green" -> { fill = new Color(16, 52, 40); border = new Color(34, 148, 102); fg = new Color(52, 218, 152); }
                case "cyan"  -> { fill = new Color(16, 44, 62); border = new Color(42, 132, 182); fg = new Color(92, 198, 248); }
                case "purple"-> { fill = new Color(44, 28, 68); border = new Color(132, 86, 208); fg = new Color(192, 152, 252); }
                case "red"   -> { fill = new Color(62, 22, 29); border = new Color(178, 56, 72); fg = new Color(252, 108, 122); }
                default      -> { fill = new Color(32, 39, 49); border = new Color(64, 74, 88); fg = new Color(162, 172, 186); }
            }
            g.setColor(fill);
            g.fillRoundRect(x, y, pw, ph, 7, 7);
            g.setColor(border);
            g.drawRoundRect(x, y, pw, ph, 7, 7);
            g.setColor(fg);
            g.drawString(p.text(), x + 6, y + 15);
            x += pw + gx;
        }
    }

    private static void drawDarkAdl(Graphics2D g, String font, String adl, int x, int y) {
        g.setFont(new Font(font, Font.BOLD, 11));
        FontMetrics fm = g.getFontMetrics();
        int bw = Math.max(30, fm.stringWidth(adl) + 12), bh = 22;
        Color fill, border, fg;
        if ("高".equals(adl)) {
            fill = new Color(64, 22, 28); border = new Color(182, 56, 70); fg = new Color(252, 108, 120);
        } else if ("中".equals(adl)) {
            fill = new Color(56, 40, 18); border = new Color(168, 112, 28); fg = new Color(250, 188, 72);
        } else {
            fill = new Color(30, 37, 48); border = new Color(62, 72, 88); fg = new Color(148, 158, 174);
        }
        g.setColor(fill);
        g.fillRoundRect(x, y, bw, bh, 7, 7);
        g.setColor(border);
        g.drawRoundRect(x, y, bw, bh, 7, 7);
        g.setColor(fg);
        g.drawString(adl, x + (bw - fm.stringWidth(adl)) / 2, y + 15);
    }

    private static void drawRight(Graphics2D g, String s, int rightX, int y) {
        g.drawString(s, rightX - g.getFontMetrics().stringWidth(s), y);
    }
}
