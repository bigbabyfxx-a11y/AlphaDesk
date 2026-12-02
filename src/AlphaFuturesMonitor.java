import java.net.ProxySelector;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

/**
 * All-Chain Binance Alpha × USDT-M Perpetual Futures Anomaly & Squeeze Monitor (v5.0.0).
 * Matches Alpha tokens across ALL blockchains (BSC, Ethereum, Solana, Base, Arbitrum, Sui, etc.)
 * against Binance USD-M Perpetual contracts, computing:
 * - 7-Day Futures Volume Ratio (量能异动 7日量比)
 * - Funding Rate & Settlement Interval (8h / 4h / 2h / 1h) & Mark-Index Basis %
 * - 1h / 4h / 24h Open Interest (OI) % Surge & OI / MarketCap Leverage Ratio
 * - Top Trader Position L/S vs Global Retail Account L/S Divergence
 * - Price × OI 4-Quadrant State, Semantic Signal Pills, ADL Risk & Upward Potential Score (0-100)
 * - Cross-market BSC On-Chain Binance Alpha Custody (0x73d8) fusion when available.
 */
final class AlphaFuturesMonitor implements AutoCloseable {
    static final String ALPHA_LIST_URL = "https://www.binance.com/bapi/defi/v1/public/wallet-direct/buw/wallet/cex/alpha/all/token/list";
    private static final List<String> FAPI_BASES = List.of("https://fapi.binance.com", "https://www.binance.com");

    record TagPill(String text, String tone) {} // tone: "amber", "green", "cyan", "purple", "red", "muted"

    record FuturesRow(
        String alphaSymbol,
        String alphaName,
        String perpSymbol,
        int multiplier,
        String chainId,
        String chainName,
        String contractAddress,
        boolean listedBinanceSpot,
        double markPrice,
        double indexPrice,
        double alphaSpotPrice,
        double basisPercent,
        double change24hPercent,
        double marketCapUsd,
        double chainLiquidityUsd,
        double futuresVolume24hUsd,
        double volumeRatio7d,
        double fundingRatePercent,
        int fundingIntervalHours,
        double openInterestUsd,
        double oiChange1hPercent,
        double oiChange4hPercent,
        double oiChange24hPercent,
        double oiToMarketCapPercent,
        double oiToChainLiqRatio,
        double topTraderLsRatio,
        double retailLsRatio,
        Double bscAlphaCustodyPercent,
        String quadrantLabel,
        String adlRisk,
        String stage,        // "SWEET" (起爆甜区), "STRONG" (强异动), "TRAP" (追高/画门警戒), "BEAR" (空头砸盘), "NORMAL"
        int potentialScore,  // 0 .. 100
        List<TagPill> tags,
        boolean deepLoaded
    ) {}

    record PerpSpec(String symbol, String baseAsset) {}
    record FundingRule(int intervalHours, double capPercent, double floorPercent) {}
    record DeepMetrics(
        double volRatio7d,
        double oiUsd,
        double oiChg1h,
        double oiChg4h,
        double oiChg24h,
        double topLsRatio,
        double retailLsRatio,
        long fetchedAtMs
    ) {}

    private final HttpClient http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .proxy(ProxySelector.getDefault())
        .build();
    private final ExecutorService enrichPool = Executors.newFixedThreadPool(6, r -> {
        Thread t = new Thread(r, "alpha-fapi-enrich");
        t.setDaemon(true);
        return t;
    });

    private volatile Map<String, PerpSpec> perpBySymbol = Map.of();
    private volatile long exchangeInfoAtMs = 0;
    private volatile Map<String, FundingRule> fundingRules = Map.of();
    private volatile long fundingInfoAtMs = 0;
    private final Map<String, DeepMetrics> deepCache = new ConcurrentHashMap<>();
    private volatile List<FuturesRow> latestRows = List.of();
    private int backgroundCursor = 0;
    private volatile String preferredBase = FAPI_BASES.get(0);

    List<FuturesRow> latestRows() {
        return latestRows;
    }

    /**
     * Refreshes all-chain Alpha × Futures rankings.
     * Calls onPhaseUpdate immediately after fast bulk phase (~1s) and again after deep OI/7dVol/LS enrichment (~3s).
     */
    List<FuturesRow> refreshAll(PositionAnomalyMonitor bscChipMonitor, Consumer<List<FuturesRow>> onPhaseUpdate) throws Exception {
        long now = System.currentTimeMillis();
        ensureExchangeAndFundingInfo(now);

        // Fetch all-chain Alpha list + bulk premiumIndex + bulk 24hr futures tickers in parallel
        CompletableFuture<Object> alphaFut = CompletableFuture.supplyAsync(() -> {
            try { return getJson(ALPHA_LIST_URL, 20); } catch (Exception e) { throw new CompletionException(e); }
        }, enrichPool);
        CompletableFuture<Object> premFut = CompletableFuture.supplyAsync(() -> {
            try { return getFapiJson("/fapi/v1/premiumIndex", 15); } catch (Exception e) { throw new CompletionException(e); }
        }, enrichPool);
        CompletableFuture<Object> tickFut = CompletableFuture.supplyAsync(() -> {
            try { return getFapiJson("/fapi/v1/ticker/24hr", 15); } catch (Exception e) { throw new CompletionException(e); }
        }, enrichPool);

        Map<?, ?> alphaRoot = AlphaMonitor.map(alphaFut.join());
        if (!(alphaRoot.get("data") instanceof List<?> alphaList)) {
            throw new IllegalStateException("Alpha 列表返回格式异常");
        }
        List<?> premList = premFut.join() instanceof List<?> l ? l : List.of();
        List<?> tickList = tickFut.join() instanceof List<?> l ? l : List.of();

        Map<String, Map<?, ?>> premMap = new HashMap<>();
        for (Object o : premList) {
            if (o instanceof Map<?, ?> m) premMap.put(AlphaMonitor.str(m.get("symbol")), m);
        }
        Map<String, Map<?, ?>> tickMap = new HashMap<>();
        for (Object o : tickList) {
            if (o instanceof Map<?, ?> m) tickMap.put(AlphaMonitor.str(m.get("symbol")), m);
        }

        // Match online Alpha tokens (all chains) against Binance USDT-M Perpetual contracts
        Map<String, FuturesRow> dedupByPerp = new LinkedHashMap<>();
        for (Object item : alphaList) {
            if (!(item instanceof Map<?, ?> t)) continue;
            if (Boolean.TRUE.equals(t.get("offline")) || Boolean.TRUE.equals(t.get("fullyDelisted"))) continue;
            if (Boolean.TRUE.equals(t.get("stockState")) || AlphaMonitor.stockToken(t)) continue;

            double alphaPrice = AlphaMonitor.num(t.get("price"));
            if (!(alphaPrice > 0)) continue;

            String sym = AlphaMonitor.str(t.get("symbol")).trim().toUpperCase(Locale.ROOT);
            String cexName = AlphaMonitor.str(t.get("cexCoinName")).trim().toUpperCase(Locale.ROOT);
            MatchCandidate match = matchPerpContract(sym, cexName, alphaPrice, premMap);
            if (match == null) continue;

            // If multiple chain entries exist for the same perp, prefer higher Alpha liquidity
            FuturesRow prevMatched = dedupByPerp.get(match.perpSymbol);
            double curLiq = AlphaMonitor.num(t.get("liquidity"));
            if (prevMatched != null && prevMatched.chainLiquidityUsd() >= curLiq) continue;

            FuturesRow row = buildRow(t, match, premMap.get(match.perpSymbol), tickMap.get(match.perpSymbol), bscChipMonitor);
            dedupByPerp.put(match.perpSymbol, row);
        }

        List<FuturesRow> initialRows = new ArrayList<>(dedupByPerp.values());
        sortByScoreDesc(initialRows);
        latestRows = initialRows;
        if (onPhaseUpdate != null) onPhaseUpdate.accept(initialRows);

        // Select top 45 priority + 25 rotating contracts whose DeepMetrics are missing or older than 180s
        List<String> toEnrich = selectSymbolsForDeepEnrichment(initialRows, now);
        if (!toEnrich.isEmpty()) {
            List<Callable<Void>> tasks = new ArrayList<>();
            for (String perpSym : toEnrich) {
                Map<?, ?> tk = tickMap.get(perpSym);
                double qv24 = tk != null ? AlphaMonitor.num(tk.get("quoteVolume")) : 0.0;
                tasks.add(() -> {
                    fetchDeepMetricsForSymbol(perpSym, qv24);
                    return null;
                });
            }
            enrichPool.invokeAll(tasks, 25, TimeUnit.SECONDS);

            // Rebuild rows with newly enriched OI, 7D Vol Ratio & L/S Ratios
            List<FuturesRow> enrichedRows = new ArrayList<>(dedupByPerp.size());
            for (Object item : alphaList) {
                if (!(item instanceof Map<?, ?> t)) continue;
                if (Boolean.TRUE.equals(t.get("offline")) || Boolean.TRUE.equals(t.get("fullyDelisted"))) continue;
                if (Boolean.TRUE.equals(t.get("stockState")) || AlphaMonitor.stockToken(t)) continue;
                double alphaPrice = AlphaMonitor.num(t.get("price"));
                if (!(alphaPrice > 0)) continue;
                String sym = AlphaMonitor.str(t.get("symbol")).trim().toUpperCase(Locale.ROOT);
                String cexName = AlphaMonitor.str(t.get("cexCoinName")).trim().toUpperCase(Locale.ROOT);
                MatchCandidate match = matchPerpContract(sym, cexName, alphaPrice, premMap);
                if (match == null) continue;
                FuturesRow cur = dedupByPerp.get(match.perpSymbol);
                if (cur != null && cur.contractAddress().equalsIgnoreCase(AlphaMonitor.str(t.get("contractAddress")))) {
                    dedupByPerp.put(match.perpSymbol, buildRow(t, match, premMap.get(match.perpSymbol), tickMap.get(match.perpSymbol), bscChipMonitor));
                }
            }
            enrichedRows.addAll(dedupByPerp.values());
            sortByScoreDesc(enrichedRows);
            latestRows = enrichedRows;
            if (onPhaseUpdate != null) onPhaseUpdate.accept(enrichedRows);
            return enrichedRows;
        }
        return initialRows;
    }

    record MatchCandidate(String perpSymbol, int multiplier) {}

    void configureForTest(Map<String, PerpSpec> specs, Map<String, FundingRule> rules, Map<String, DeepMetrics> deep) {
        this.perpBySymbol = new HashMap<>(specs);
        this.fundingRules = new HashMap<>(rules);
        this.deepCache.clear();
        this.deepCache.putAll(deep);
    }

    MatchCandidate matchPerpContract(String sym, String cexName, double alphaPrice, Map<String, Map<?, ?>> premMap) {
        List<MatchCandidate> candidates = new ArrayList<>(6);
        if (!cexName.isEmpty()) {
            candidates.add(new MatchCandidate(cexName + "USDT", 1));
            candidates.add(new MatchCandidate("1000" + cexName + "USDT", 1000));
            candidates.add(new MatchCandidate("1000000" + cexName + "USDT", 1_000_000));
        }
        if (!sym.isEmpty()) {
            candidates.add(new MatchCandidate(sym + "USDT", 1));
            candidates.add(new MatchCandidate("1000" + sym + "USDT", 1000));
            candidates.add(new MatchCandidate("1000000" + sym + "USDT", 1_000_000));
        }
        for (MatchCandidate c : candidates) {
            if (!perpBySymbol.containsKey(c.perpSymbol)) continue;
            Map<?, ?> prem = premMap.get(c.perpSymbol);
            if (prem == null) continue;
            double mark = AlphaMonitor.num(prem.get("markPrice"));
            if (!(mark > 0)) continue;
            double normalizedPerpPrice = mark / c.multiplier;
            double ratio = normalizedPerpPrice / alphaPrice;
            // Price sanity guard prevents cross-chain same-ticker collisions!
            if (ratio >= 0.58 && ratio <= 1.55) {
                return c;
            }
        }
        return null;
    }

    FuturesRow buildRow(
        Map<?, ?> alphaToken,
        MatchCandidate match,
        Map<?, ?> prem,
        Map<?, ?> tick,
        PositionAnomalyMonitor bscChipMonitor
    ) {
        String perpSym = match.perpSymbol;
        String alphaSym = AlphaMonitor.str(alphaToken.get("symbol"));
        String alphaName = AlphaMonitor.str(alphaToken.get("name"));
        String chainId = AlphaMonitor.str(alphaToken.get("chainId"));
        String chainName = normalizeChainName(chainId, AlphaMonitor.str(alphaToken.get("chainName")));
        String contract = AlphaMonitor.str(alphaToken.get("contractAddress"));
        boolean listedSpot = Boolean.TRUE.equals(alphaToken.get("listingCex"));

        double alphaPrice = AlphaMonitor.num(alphaToken.get("price"));
        double markPrice = prem != null ? AlphaMonitor.num(prem.get("markPrice")) : 0;
        double indexPrice = prem != null ? AlphaMonitor.num(prem.get("indexPrice")) : 0;
        double fundingPct = prem != null ? AlphaMonitor.num(prem.get("lastFundingRate")) * 100.0 : 0.0;
        double basisPct = (markPrice > 0 && indexPrice > 0) ? 100.0 * (markPrice - indexPrice) / indexPrice : 0.0;

        FundingRule rule = fundingRules.getOrDefault(perpSym, new FundingRule(8, 2.0, -2.0));
        double chg24h = tick != null ? AlphaMonitor.num(tick.get("priceChangePercent")) : AlphaMonitor.num(alphaToken.get("percentChange24h"));
        double futVol24h = tick != null ? AlphaMonitor.num(tick.get("quoteVolume")) : 0.0;
        double mc = AlphaMonitor.num(alphaToken.get("marketCap"));
        double chainLiq = AlphaMonitor.num(alphaToken.get("liquidity"));

        DeepMetrics deep = deepCache.get(perpSym);
        boolean hasDeep = deep != null;
        double volRatio7d = hasDeep ? deep.volRatio7d() : Double.NaN;
        double oiUsd = hasDeep ? deep.oiUsd() : Double.NaN;
        double oi1h = hasDeep ? deep.oiChg1h() : Double.NaN;
        double oi4h = hasDeep ? deep.oiChg4h() : Double.NaN;
        double oi24h = hasDeep ? deep.oiChg24h() : Double.NaN;
        double topLs = hasDeep ? deep.topLsRatio() : Double.NaN;
        double retailLs = hasDeep ? deep.retailLsRatio() : Double.NaN;

        double oiToMcPct = (Double.isFinite(oiUsd) && oiUsd > 0 && mc > 0) ? 100.0 * oiUsd / mc : Double.NaN;
        double oiToLiq = (Double.isFinite(oiUsd) && oiUsd > 0 && chainLiq > 1_000) ? oiUsd / chainLiq : Double.NaN;

        Double bscAlphaPct = null;
        if ("56".equals(chainId) && bscChipMonitor != null && !contract.isEmpty()) {
            bscAlphaPct = bscChipMonitor.cachedAlphaCustodyPercent(contract);
        }

        // Price × OI 4-Quadrant Classification
        String quadrant = "待加载OI";
        if (Double.isFinite(oi1h) || Double.isFinite(oi24h)) {
            double refOiChg = Double.isFinite(oi1h) && Math.abs(oi1h) >= 2.0 ? oi1h : (Double.isFinite(oi24h) ? oi24h : 0);
            if (chg24h >= 2.0 && refOiChg >= 3.0) quadrant = "价涨OI增·多头强推";
            else if (chg24h >= 5.0 && refOiChg <= -3.0) quadrant = "价涨OI减·空头回补";
            else if (chg24h <= -2.0 && refOiChg >= 3.0) quadrant = "价跌OI增·主力开空";
            else if (chg24h <= -5.0 && refOiChg <= -3.0) quadrant = "价跌OI减·多头出清";
            else quadrant = "震荡蓄势";
        }

        // ADL / Liquidation Queue Risk Estimation
        String adl = estimateAdlRisk(fundingPct, rule, oi24h, oiToMcPct, chg24h);

        // Build Semantic Signal Pills (prioritized so core squeeze & risk pills never get truncated) & Score (0..100)
        List<TagPill> coreTags = new ArrayList<>();
        List<TagPill> extraTags = new ArrayList<>();
        List<TagPill> warningTags = new ArrayList<>();
        double score = 18.0;

        // 1. Volume anomaly score (0..24)
        if (Double.isFinite(volRatio7d) && volRatio7d >= 1.5) {
            score += Math.min(24.0, (volRatio7d - 1.0) * 3.8);
            if (volRatio7d >= 2.5) {
                coreTags.add(new TagPill(String.format(Locale.ROOT, "放量 %.1fx", volRatio7d), "amber"));
            }
        } else if (mc > 0 && futVol24h / mc >= 1.5) {
            score += Math.min(16.0, (futVol24h / mc) * 3.0);
        }

        // 2. OI expansion & OI/MC leverage score (0..26)
        if (Double.isFinite(oi1h) && oi1h >= 8.0) {
            score += Math.min(12.0, oi1h * 0.6);
        }
        if (Double.isFinite(oi24h) && oi24h >= 20.0) {
            score += Math.min(15.0, oi24h * 0.12);
            coreTags.add(new TagPill(String.format(Locale.ROOT, "OI飙升 +%.0f%%", oi24h), "green"));
            if (Double.isFinite(oi1h) && oi1h >= 12.0) {
                extraTags.add(new TagPill(String.format(Locale.ROOT, "1h OI +%d%%", Math.round(oi1h)), "green"));
            }
        } else if (Double.isFinite(oi1h) && oi1h >= 8.0) {
            coreTags.add(new TagPill(String.format(Locale.ROOT, "1h OI +%d%%", Math.round(oi1h)), "green"));
        }
        if (Double.isFinite(oiToMcPct) && oiToMcPct >= 50.0) {
            score += 4.0;
            extraTags.add(new TagPill(String.format(Locale.ROOT, "高控盘OI/MC %.0f%%", oiToMcPct), "cyan"));
        }

        // 3. Short-squeeze funding & interval & basis fuel (0..24)
        if (fundingPct <= -0.05) {
            score += Math.min(20.0, Math.abs(fundingPct) * 28.0);
            if (fundingPct <= -0.12) {
                coreTags.add(new TagPill("极负费率轧空", "green"));
            } else {
                coreTags.add(new TagPill("负费率逼空", "cyan"));
            }
        }
        if (rule.intervalHours <= 4 && fundingPct < -0.02) {
            score += 4.0;
            extraTags.add(new TagPill(rule.intervalHours + "h高频结算", "cyan"));
        } else if (basisPct <= -0.35) {
            score += 3.0;
            extraTags.add(new TagPill(String.format(Locale.ROOT, "深度贴水 %.2f%%", basisPct), "cyan"));
        }

        // 4. Whale vs Retail L/S Divergence + BSC Custody Lock (0..16)
        if (Double.isFinite(topLs) && Double.isFinite(retailLs)) {
            if (topLs >= 1.30 && retailLs <= 0.78) {
                score += 11.0;
                coreTags.add(new TagPill("大户多·散户空", "purple"));
            } else if (chg24h >= 25.0 && topLs < 0.90 && retailLs > 1.35) {
                score -= 8.0;
                warningTags.add(new TagPill("大户转空背离", "red"));
            }
        }
        if (!listedSpot) {
            score += 3.0;
        }
        if (bscAlphaPct != null && bscAlphaPct >= 25.0) {
            score += 4.0;
            extraTags.add(new TagPill(String.format(Locale.ROOT, "站内锁筹 %.0f%%", bscAlphaPct), "purple"));
        }

        // 5. Stage classification & anti-chase-high ("防画门") adjustment
        String stage;
        boolean oiExhausting = Double.isFinite(oi1h) && oi1h <= -4.0 && chg24h >= 18.0;
        boolean overextended = chg24h >= 45.0
            || (chg24h >= 28.0 && fundingPct >= -0.012)
            || oiExhausting;

        if (overextended) {
            stage = "TRAP";
            score -= (chg24h >= 60.0 ? 12.0 : 7.0);
            warningTags.add(0, new TagPill("追高防画门", "red"));
        } else if (chg24h <= -10.0 && Double.isFinite(oi1h) && oi1h >= 5.0) {
            stage = "BEAR";
            score = Math.min(score, 48.0);
            warningTags.add(0, new TagPill("主力加空砸盘", "red"));
        } else if (chg24h >= -6.0 && chg24h <= 22.0
            && ((Double.isFinite(volRatio7d) && volRatio7d >= 2.2)
                || (Double.isFinite(oi24h) && oi24h >= 25.0)
                || (Double.isFinite(oi1h) && oi1h >= 8.0)
                || fundingPct <= -0.10)) {
            stage = "SWEET";
            score += 9.0; // Early breakout sweet-spot bonus!
        } else if (score >= 52.0 || chg24h >= 18.0) {
            stage = "STRONG";
        } else {
            stage = "NORMAL";
        }

        List<TagPill> tags = new ArrayList<>();
        tags.addAll(coreTags);
        // Ensure warning pills (e.g. "追高防画门") are always visible right alongside core momentum pills
        for (TagPill wt : warningTags) {
            if (tags.size() >= 4) tags.set(tags.size() - 1, wt);
            else tags.add(wt);
        }
        for (TagPill et : extraTags) {
            if (tags.size() >= 4) break;
            tags.add(et);
        }
        if (tags.isEmpty()) {
            tags.add(new TagPill(listedSpot ? "期现同步" : "纯Alpha合约", "muted"));
        }

        int finalScore = (int) Math.round(Math.max(5.0, Math.min(99.0, score)));
        return new FuturesRow(
            alphaSym, alphaName, perpSym, match.multiplier, chainId, chainName, contract, listedSpot,
            markPrice, indexPrice, alphaPrice, basisPct, chg24h,
            mc, chainLiq, futVol24h, volRatio7d,
            fundingPct, rule.intervalHours,
            oiUsd, oi1h, oi4h, oi24h, oiToMcPct, oiToLiq,
            topLs, retailLs, bscAlphaPct,
            quadrant, adl, stage, finalScore, tags, hasDeep
        );
    }

    private static String estimateAdlRisk(double fundingPct, FundingRule rule, double oi24h, double oiToMcPct, double chg24h) {
        double absFund = Math.abs(fundingPct);
        double cap = Math.max(0.3, Math.abs(rule.floorPercent));
        boolean extremeFund = absFund >= 0.50 || absFund >= cap * 0.65;
        boolean hugeOi = (Double.isFinite(oi24h) && oi24h >= 100.0) || (Double.isFinite(oiToMcPct) && oiToMcPct >= 65.0);
        if ((extremeFund && hugeOi) || absFund >= 1.0 || (hugeOi && Math.abs(chg24h) >= 40.0)) return "高";
        if (absFund >= 0.15 || (Double.isFinite(oi24h) && oi24h >= 45.0) || Math.abs(chg24h) >= 25.0) return "中";
        return "低";
    }

    private List<String> selectSymbolsForDeepEnrichment(List<FuturesRow> rows, long now) {
        List<FuturesRow> rankedByPreActivity = new ArrayList<>(rows);
        rankedByPreActivity.sort((a, b) -> {
            double sa = Math.abs(a.fundingRatePercent()) * 40 + Math.abs(a.change24hPercent()) * 0.5
                + (a.marketCapUsd() > 0 ? Math.min(30, a.futuresVolume24hUsd() / a.marketCapUsd() * 4) : 0);
            double sb = Math.abs(b.fundingRatePercent()) * 40 + Math.abs(b.change24hPercent()) * 0.5
                + (b.marketCapUsd() > 0 ? Math.min(30, b.futuresVolume24hUsd() / b.marketCapUsd() * 4) : 0);
            return Double.compare(sb, sa);
        });

        LinkedHashSet<String> chosen = new LinkedHashSet<>();
        for (int i = 0; i < Math.min(45, rankedByPreActivity.size()); i++) {
            String sym = rankedByPreActivity.get(i).perpSymbol();
            DeepMetrics dm = deepCache.get(sym);
            if (dm == null || now - dm.fetchedAtMs() >= 180_000L) chosen.add(sym);
        }
        // Also rotate through remaining symbols so the whole universe gets populated smoothly
        if (!rows.isEmpty()) {
            int addedRot = 0;
            synchronized (this) {
                for (int i = 0; i < rows.size() && addedRot < 25; i++) {
                    int idx = (backgroundCursor + i) % rows.size();
                    String sym = rows.get(idx).perpSymbol();
                    DeepMetrics dm = deepCache.get(sym);
                    if ((dm == null || now - dm.fetchedAtMs() >= 300_000L) && chosen.add(sym)) {
                        addedRot++;
                    }
                }
                backgroundCursor = (backgroundCursor + 25) % rows.size();
            }
        }
        return new ArrayList<>(chosen);
    }

    private void fetchDeepMetricsForSymbol(String perpSym, double quoteVol24h) {
        double volRatio7d = Double.NaN;
        double oiUsd = Double.NaN, oi1h = Double.NaN, oi4h = Double.NaN, oi24h = Double.NaN;
        double topLs = Double.NaN, retailLs = Double.NaN;

        // 1. 7-Day Daily Klines -> 7D Volume Ratio
        try {
            Object klObj = getFapiJson("/fapi/v1/klines?symbol=" + perpSym + "&interval=1d&limit=8", 10);
            if (klObj instanceof List<?> klines && klines.size() >= 2) {
                int completedCount = klines.size() - 1;
                double sumPrevQuoteVol = 0;
                int validDays = 0;
                for (int i = 0; i < completedCount; i++) {
                    if (klines.get(i) instanceof List<?> candle && candle.size() > 7) {
                        double qv = AlphaMonitor.num(candle.get(7));
                        if (qv > 0) { sumPrevQuoteVol += qv; validDays++; }
                    }
                }
                if (validDays > 0) {
                    double avg7d = sumPrevQuoteVol / validDays;
                    double curVol = quoteVol24h;
                    if (!(curVol > 0) && klines.get(klines.size() - 1) instanceof List<?> todayCandle && todayCandle.size() > 7) {
                        curVol = AlphaMonitor.num(todayCandle.get(7));
                    }
                    if (avg7d > 0 && curVol > 0) {
                        volRatio7d = curVol / avg7d;
                    }
                }
            }
        } catch (Exception ignored) {}

        // 2. Open Interest History (1h period, 25 points = 24h span)
        try {
            Object oiObj = getFapiJson("/futures/data/openInterestHist?symbol=" + perpSym + "&period=1h&limit=25", 10);
            if (oiObj instanceof List<?> hist && !hist.isEmpty()) {
                Map<?, ?> latest = AlphaMonitor.map(hist.get(hist.size() - 1));
                oiUsd = AlphaMonitor.num(latest.get("sumOpenInterestValue"));
                if (hist.size() >= 2 && oiUsd > 0) {
                    double prev1h = AlphaMonitor.num(AlphaMonitor.map(hist.get(hist.size() - 2)).get("sumOpenInterestValue"));
                    if (prev1h > 0) oi1h = 100.0 * (oiUsd - prev1h) / prev1h;
                }
                if (hist.size() >= 5 && oiUsd > 0) {
                    double prev4h = AlphaMonitor.num(AlphaMonitor.map(hist.get(hist.size() - 5)).get("sumOpenInterestValue"));
                    if (prev4h > 0) oi4h = 100.0 * (oiUsd - prev4h) / prev4h;
                }
                if (hist.size() >= 3 && oiUsd > 0) {
                    double first = AlphaMonitor.num(AlphaMonitor.map(hist.get(0)).get("sumOpenInterestValue"));
                    if (first > 0) oi24h = 100.0 * (oiUsd - first) / first;
                }
            }
        } catch (Exception ignored) {}

        // 3. Top Trader Position L/S Ratio & Global Retail Account L/S Ratio
        try {
            Object topObj = getFapiJson("/futures/data/topLongShortPositionRatio?symbol=" + perpSym + "&period=1h&limit=1", 8);
            if (topObj instanceof List<?> l && !l.isEmpty()) {
                topLs = AlphaMonitor.num(AlphaMonitor.map(l.get(l.size() - 1)).get("longShortRatio"));
            }
            Object globObj = getFapiJson("/futures/data/globalLongShortAccountRatio?symbol=" + perpSym + "&period=1h&limit=1", 8);
            if (globObj instanceof List<?> l && !l.isEmpty()) {
                retailLs = AlphaMonitor.num(AlphaMonitor.map(l.get(l.size() - 1)).get("longShortRatio"));
            }
        } catch (Exception ignored) {}

        deepCache.put(perpSym, new DeepMetrics(volRatio7d, oiUsd, oi1h, oi4h, oi24h, topLs, retailLs, System.currentTimeMillis()));
    }

    private synchronized void ensureExchangeAndFundingInfo(long now) throws Exception {
        if (perpBySymbol.isEmpty() || now - exchangeInfoAtMs >= 1_800_000L) {
            Map<?, ?> exch = AlphaMonitor.map(getFapiJson("/fapi/v1/exchangeInfo", 20));
            Map<String, PerpSpec> parsed = new HashMap<>();
            if (exch.get("symbols") instanceof List<?> syms) {
                for (Object o : syms) {
                    if (!(o instanceof Map<?, ?> s)) continue;
                    if ("PERPETUAL".equals(AlphaMonitor.str(s.get("contractType")))
                        && "USDT".equals(AlphaMonitor.str(s.get("quoteAsset")))
                        && "TRADING".equals(AlphaMonitor.str(s.get("status")))) {
                        String sym = AlphaMonitor.str(s.get("symbol"));
                        parsed.put(sym, new PerpSpec(sym, AlphaMonitor.str(s.get("baseAsset"))));
                    }
                }
            }
            if (!parsed.isEmpty()) {
                perpBySymbol = parsed;
                exchangeInfoAtMs = now;
            }
        }
        if (fundingRules.isEmpty() || now - fundingInfoAtMs >= 900_000L) {
            try {
                Object finfo = getFapiJson("/fapi/v1/fundingInfo", 12);
                if (finfo instanceof List<?> list) {
                    Map<String, FundingRule> rules = new HashMap<>();
                    for (Object o : list) {
                        if (!(o instanceof Map<?, ?> m)) continue;
                        String sym = AlphaMonitor.str(m.get("symbol"));
                        int hrs = (int) AlphaMonitor.num(m.get("fundingIntervalHours"));
                        if (hrs <= 0) hrs = 8;
                        double cap = AlphaMonitor.num(m.get("adjustedFundingRateCap")) * 100.0;
                        double flr = AlphaMonitor.num(m.get("adjustedFundingRateFloor")) * 100.0;
                        rules.put(sym, new FundingRule(hrs, cap > 0 ? cap : 2.0, flr < 0 ? flr : -2.0));
                    }
                    fundingRules = rules;
                    fundingInfoAtMs = now;
                }
            } catch (Exception ignored) {}
        }
    }

    private static void sortByScoreDesc(List<FuturesRow> rows) {
        rows.sort((a, b) -> {
            int cmp = Integer.compare(b.potentialScore(), a.potentialScore());
            if (cmp != 0) return cmp;
            return Double.compare(b.futuresVolume24hUsd(), a.futuresVolume24hUsd());
        });
    }

    static String normalizeChainName(String chainId, String rawName) {
        if (rawName != null && !rawName.isBlank()) {
            String n = rawName.trim();
            if (n.equalsIgnoreCase("BNB Smart Chain") || n.equalsIgnoreCase("BSC")) return "BSC";
            return n;
        }
        return switch (chainId) {
            case "56" -> "BSC";
            case "1" -> "Ethereum";
            case "8453" -> "Base";
            case "42161" -> "Arbitrum";
            case "501", "solana", "CT_501" -> "Solana";
            case "784", "sui", "CT_784" -> "Sui";
            case "146" -> "Sonic";
            case "137" -> "Polygon";
            case "43114" -> "Avalanche";
            default -> chainId.isEmpty() ? "Multi" : "Chain-" + chainId;
        };
    }

    private Object getFapiJson(String pathAndQuery, int timeoutSec) throws Exception {
        String primary = preferredBase;
        try {
            return getJson(primary + pathAndQuery, timeoutSec);
        } catch (Exception firstErr) {
            for (String alt : FAPI_BASES) {
                if (alt.equals(primary)) continue;
                try {
                    Object res = getJson(alt + pathAndQuery, timeoutSec);
                    preferredBase = alt;
                    return res;
                } catch (Exception ignored) {}
            }
            throw firstErr;
        }
    }

    private Object getJson(String url, int timeoutSec) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(timeoutSec))
            .header("Accept", "application/json")
            .header("User-Agent", "Mozilla/5.0 AlphaDesk/5.0")
            .GET()
            .build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 200) throw new IllegalStateException("HTTP " + resp.statusCode());
        return new AlphaMonitor.Json(resp.body()).parse();
    }

    @Override
    public void close() {
        enrichPool.shutdownNow();
    }
}
