import org.web3j.protocol.Web3j;
import org.web3j.protocol.Web3jService;
import org.web3j.protocol.core.DefaultBlockParameterName;
import org.web3j.protocol.core.Request;
import org.web3j.protocol.core.methods.request.Transaction;
import org.web3j.protocol.core.methods.response.EthCall;
import org.web3j.protocol.core.methods.response.EthLog;
import org.web3j.protocol.core.methods.response.Log;
import org.web3j.protocol.http.HttpService;

import java.io.BufferedWriter;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Multi-layer BSC position, institutional custody & chip anomaly engine (v4.8.0):
 * 1) Built-in BSC Entity Dictionary: separates Binance Alpha 2.0 Custody (0x73d8...46db),
 *    PancakeSwap V4 Infinity Vault (0x238a...e6c4), Uniswap V4 PoolManager (0x28e2...e9df),
 *    major CEX hot wallets (Bybit/Gate/KuCoin/MEXC/Binance), and cross-token market makers (0x5437...b3a3).
 * 2) Block-level real-time Binance Alpha 2.0 custody inflow/outflow monitor via free eth_call.
 * 3) GoPlus real external whale Top-10 & Dev sell-off snapshot comparison.
 * 4) On-chain whale transfer & 1-to-many wallet split scanner + read-only watch-wallet guardian.
 */
final class PositionAnomalyMonitor implements AutoCloseable {
    static final String PUBLIC_BSC_RPC = "https://bsc-dataseed-public.bnbchain.org";
    static final String TRANSFER_TOPIC = "0xddf252ad1be2c89b69c2b068fc378daa952ba7f163c4a11628f55a4df523b3ef";

    static final String BINANCE_ALPHA_CUSTODY = "0x73d8bd54f7cf5fab43fe4ef40a62d390644946db";
    static final String PANCAKE_V4_VAULT = "0x238a358808379702088667322f80ac48bad5e6c4";
    static final String UNISWAP_V4_MANAGER = "0x28e2ea090877bf75740558f6bfb36a5ffee9e9df";
    static final String ALPHA_CROSS_MM = "0x543714f349970cd3b02d6dc6a85ac8641f2bb3a3";

    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final HttpClient HTTP = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .proxy(ProxySelector.getDefault())
        .build();

    static final Set<String> BURN_ADDRESSES = Set.of(
        "0x0000000000000000000000000000000000000000",
        "0x000000000000000000000000000000000000dead",
        "0x0000000000000000000000000000000000000001"
    );

    static final Set<String> V4_POOL_VAULTS = Set.of(
        PANCAKE_V4_VAULT,
        UNISWAP_V4_MANAGER
    );

    static final Set<String> CEX_CUSTODY_WALLETS = Set.of(
        BINANCE_ALPHA_CUSTODY,
        "0xf89d7b9c864f589bbf53a82105107622b35eaa40", // Bybit
        "0x0d0707963952f2fba59dd06f2b425ace40b492fe", // Gate.io
        "0x53f78a071d04224b8e254e243fffc6d9f2f3fa23", // KuCoin
        "0x4982085c9e2f89f2ecb8131eca71afad896e89cb", // MEXC
        "0x8894e0a0c962cb723c1976a4421c95949be2d4e3", // Binance Hot 6
        "0x28c6c06298d514db089934071355e5743bf21d60"  // Binance Hot 14
    );

    static final Map<String, String> KNOWN_ENTITY_LABELS = Map.ofEntries(
        Map.entry(BINANCE_ALPHA_CUSTODY, "币安Alpha总仓"),
        Map.entry(PANCAKE_V4_VAULT, "PancakeV4金库"),
        Map.entry(UNISWAP_V4_MANAGER, "UniswapV4池管"),
        Map.entry(ALPHA_CROSS_MM, "Alpha跨币做市商"),
        Map.entry("0xf89d7b9c864f589bbf53a82105107622b35eaa40", "Bybit热钱包"),
        Map.entry("0x0d0707963952f2fba59dd06f2b425ace40b492fe", "Gate热钱包"),
        Map.entry("0x53f78a071d04224b8e254e243fffc6d9f2f3fa23", "KuCoin热钱包"),
        Map.entry("0x4982085c9e2f89f2ecb8131eca71afad896e89cb", "MEXC热钱包"),
        Map.entry("0x8894e0a0c962cb723c1976a4421c95949be2d4e3", "币安热钱包6"),
        Map.entry("0x28c6c06298d514db089934071355e5743bf21d60", "币安热钱包14"),
        Map.entry("0x000000000000000000000000000000000000dead", "黑洞销毁"),
        Map.entry("0x0000000000000000000000000000000000000000", "零地址销毁")
    );

    static String entityTag(String rawAddress, Map<String, String> userLabels) {
        if (rawAddress == null) return "";
        String key = rawAddress.toLowerCase(Locale.ROOT);
        if (userLabels != null) {
            String custom = userLabels.get(key);
            if (custom != null && !custom.isBlank()) return custom;
        }
        return KNOWN_ENTITY_LABELS.getOrDefault(key, "");
    }

    static String formatHolderAddress(String rawAddress, String apiTag, Map<String, String> userLabels) {
        String tag = entityTag(rawAddress, userLabels);
        if (tag.isEmpty() && apiTag != null && !apiTag.isBlank()) tag = apiTag.trim();
        return tag.isEmpty() ? rawAddress : rawAddress + "  [" + tag + "]";
    }

    record HolderEntry(String address, BigDecimal balance, double supplyPercent, boolean contract, boolean locked, String tag) {}

    record ChipSummary(
        String contractAddress,
        String symbol,
        double priceUsd,
        long holderCount,
        long holderCountDelta,
        double binanceAlphaPercent,
        double binanceAlphaDelta,
        double top10RealPercent,
        double top10RealDelta,
        double creatorPercent,
        String statusText,
        String checkedTime
    ) {}

    record AnomalyEvent(
        String time,
        String symbol,
        String contractAddress,
        String category,
        String magnitude,
        String detail,
        String refTarget
    ) {}

    private record SavedChipSnapshot(
        long timestampMs,
        long holderCount,
        double binanceAlphaPercent,
        double top10RealPercent,
        String creatorAddress,
        BigDecimal creatorBalance,
        double creatorPercent,
        Map<String, HolderEntry> realTopHolders
    ) {}

    private record AlphaCustodyReading(BigDecimal balance, BigDecimal totalSupply, double percent, long timeMs) {}
    private record GuardedHoldState(BigDecimal balance, double peakLiquidityUsd, double lastPriceUsd) {}

    private final Path detailDir;
    private final Path anomalyCsv;
    private final Map<String, ChipSummary> latestSummaries = new ConcurrentHashMap<>();
    private final Map<String, SavedChipSnapshot> chipSnapshots = new ConcurrentHashMap<>();
    private final Map<String, AlphaCustodyReading> liveAlphaCustody = new ConcurrentHashMap<>();
    private final Map<String, BigInteger> whaleScanCursors = new ConcurrentHashMap<>();
    private final Set<String> seenWhaleEvents = ConcurrentHashMap.newKeySet();
    private final Map<String, GuardedHoldState> guardedBalances = new ConcurrentHashMap<>();
    private final Map<String, Integer> decimalsCache = new ConcurrentHashMap<>();
    private final Map<String, BigDecimal> totalSupplyCache = new ConcurrentHashMap<>();
    private String lastGuardedWallet = "";
    private int roundRobinCursor = 0;

    private String activeRpc = "";
    private Web3jService rpcService;
    private Web3j web3;
    private boolean logsDisabledOnNode;

    PositionAnomalyMonitor(Path baseDir) {
        this.detailDir = baseDir.resolve("detail-data");
        this.anomalyCsv = baseDir.resolve("position-anomalies.csv");
    }

    Collection<ChipSummary> summaries() {
        return latestSummaries.values();
    }

    ChipSummary summaryFor(String address) {
        return latestSummaries.get(address.toLowerCase(Locale.ROOT));
    }

    Double cachedAlphaCustodyPercent(String address) {
        String key = address.toLowerCase(Locale.ROOT);
        AlphaCustodyReading r = liveAlphaCustody.get(key);
        if (r != null && Double.isFinite(r.percent())) return r.percent();
        ChipSummary s = latestSummaries.get(key);
        return s != null ? s.binanceAlphaPercent() : null;
    }

    /**
     * Queries real-time V4 Singleton Vault (PancakeSwap Infinity + Uniswap V4) locked token value via eth_call.
     * Prevents false "low DEX liquidity" rejections when DEX Screener misses V4 singleton pools!
     */
    synchronized double queryV4VaultTokenValueUsd(String tokenAddress, double priceUsd, String configuredRpc) {
        if (!(priceUsd > 0) || tokenAddress == null || !tokenAddress.toLowerCase(Locale.ROOT).matches("0x[0-9a-f]{40}"))
            return 0.0;
        String token = tokenAddress.toLowerCase(Locale.ROOT);
        String endpoint = (configuredRpc != null && AlphaMonitor.validRpc(configuredRpc)) ? configuredRpc : PUBLIC_BSC_RPC;
        try {
            ensureRpc(endpoint);
            int dec = resolveDecimals(token, Map.of());
            if (dec < 0) return 0.0;
            BigDecimal totalTokens = BigDecimal.ZERO;
            for (String vault : V4_POOL_VAULTS) {
                BigDecimal bal = callBalanceOf(token, vault, dec);
                if (bal != null && bal.signum() > 0) totalTokens = totalTokens.add(bal);
            }
            return totalTokens.doubleValue() * priceUsd;
        } catch (Exception ignored) {
            return 0.0;
        }
    }

    /**
     * Block-accurate real-time tracker for Binance Alpha 2.0 Custody (0x73d8...46db) inflow/outflow!
     * Uses standard eth_call (works on free public BSC RPC with zero delay and no private key).
     */
    synchronized List<AnomalyEvent> scanLiveBinanceAlphaCustody(
        String configuredRpc,
        List<String> priorityContracts,
        Map<String, Map<?, ?>> tokenDataMap,
        double minFlowUsd
    ) {
        if (priorityContracts.isEmpty()) return List.of();
        String endpoint = (configuredRpc != null && AlphaMonitor.validRpc(configuredRpc)) ? configuredRpc : PUBLIC_BSC_RPC;
        List<AnomalyEvent> events = new ArrayList<>();
        String nowStr = LocalDateTime.now().format(TS_FMT);
        long nowMs = System.currentTimeMillis();
        int limit = Math.min(20, priorityContracts.size());

        try {
            ensureRpc(endpoint);
            for (int i = 0; i < limit; i++) {
                String tokenAddr = priorityContracts.get(i).toLowerCase(Locale.ROOT);
                if (!tokenAddr.matches("0x[0-9a-f]{40}")) continue;
                Map<?, ?> info = tokenDataMap.getOrDefault(tokenAddr, Map.of());
                int dec = resolveDecimals(tokenAddr, info);
                if (dec < 0) continue;

                BigDecimal bal = callBalanceOf(tokenAddr, BINANCE_ALPHA_CUSTODY, dec);
                if (bal == null) continue;
                BigDecimal supply = resolveTotalSupply(tokenAddr, dec, info);
                double pct = (supply != null && supply.signum() > 0)
                    ? bal.divide(supply, 6, RoundingMode.HALF_UP).doubleValue() * 100.0
                    : 0.0;
                pct = Math.min(100.0, Math.max(0.0, pct));

                AlphaCustodyReading prev = liveAlphaCustody.put(tokenAddr, new AlphaCustodyReading(bal, supply, pct, nowMs));
                double price = AlphaMonitor.num(info.get("price"));
                String symbol = AlphaMonitor.str(info.get("symbol"));
                if (symbol.isEmpty()) symbol = AlphaMonitor.shortAddress(tokenAddr);

                // Update existing ChipSummary with fresh live Binance Alpha % if present
                ChipSummary oldSum = latestSummaries.get(tokenAddr);
                double pctDelta = prev == null ? 0.0 : pct - prev.percent();
                if (oldSum != null) {
                    latestSummaries.put(tokenAddr, new ChipSummary(
                        oldSum.contractAddress(), symbol, price > 0 ? price : oldSum.priceUsd(),
                        oldSum.holderCount(), oldSum.holderCountDelta(),
                        pct, pctDelta, oldSum.top10RealPercent(), oldSum.top10RealDelta(),
                        oldSum.creatorPercent(), oldSum.statusText(),
                        LocalDateTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss"))
                    ));
                }

                if (prev == null) continue;
                BigDecimal tokenDiff = bal.subtract(prev.balance());
                if (tokenDiff.signum() == 0) continue;
                double flowUsd = price > 0 ? tokenDiff.abs().doubleValue() * price : 0.0;
                double absPctShift = Math.abs(pctDelta);

                if (flowUsd >= Math.max(3_000, minFlowUsd) || absPctShift >= 0.30) {
                    boolean inflow = tokenDiff.signum() > 0;
                    String cat = inflow ? "币安站内抢筹净流入" : "币安站内砸盘净流出";
                    String mag = String.format(Locale.ROOT, "%+.2f%%%s", pctDelta,
                        flowUsd > 0 ? " ($" + AlphaMonitor.compact(flowUsd) + ")" : "");
                    String detail = String.format(Locale.ROOT,
                        "币安Alpha总仓(0x73d8) %s %s %s%s，站内托管占比 %.2f%% -> %.2f%%",
                        inflow ? "净增持" : "净流出",
                        AlphaMonitor.compactAmount(tokenDiff.abs()), symbol,
                        flowUsd > 0 ? "（约 $" + AlphaMonitor.compact(flowUsd) + "）" : "",
                        prev.percent(), pct);
                    events.add(new AnomalyEvent(nowStr, symbol, tokenAddr, cat, mag, detail, BINANCE_ALPHA_CUSTODY));
                }
            }
        } catch (Exception ignored) {}

        for (AnomalyEvent ev : events) persistEvent(ev);
        return events;
    }

    /**
     * Checks GoPlus top-10 holders (separating V4 vaults, CEX custody, and real external whales) & creator holdings.
     */
    List<AnomalyEvent> inspectProjectChips(
        List<String> priorityContracts,
        Map<String, Map<?, ?>> tokenDataMap,
        double whaleDeltaSupplyPctThreshold
    ) {
        if (priorityContracts.isEmpty()) return List.of();
        List<AnomalyEvent> events = new ArrayList<>();
        int batchSize = Math.min(8, priorityContracts.size());
        List<String> batch = new ArrayList<>(batchSize);
        synchronized (this) {
            for (int i = 0; i < batchSize; i++) {
                int idx = (roundRobinCursor + i) % priorityContracts.size();
                batch.add(priorityContracts.get(idx));
            }
            roundRobinCursor = (roundRobinCursor + batchSize) % Math.max(1, priorityContracts.size());
        }

        for (String rawAddr : batch) {
            String address = rawAddr.toLowerCase(Locale.ROOT);
            if (!address.matches("0x[0-9a-f]{40}")) continue;
            Map<?, ?> marketToken = tokenDataMap.getOrDefault(address, Map.of());
            String symbol = AlphaMonitor.str(marketToken.get("symbol"));
            if (symbol.isEmpty()) symbol = AlphaMonitor.shortAddress(address);
            double price = AlphaMonitor.num(marketToken.get("price"));

            try {
                SavedChipSnapshot current = fetchGoPlusChipSnapshot(address, marketToken);
                if (current != null) {
                    // Prefer live block-level Binance Alpha reading if we already queried it
                    AlphaCustodyReading liveAlpha = liveAlphaCustody.get(address);
                    if (liveAlpha != null && liveAlpha.percent() > 0) {
                        current = new SavedChipSnapshot(
                            current.timestampMs(), current.holderCount(), liveAlpha.percent(),
                            current.top10RealPercent(), current.creatorAddress(), current.creatorBalance(),
                            current.creatorPercent(), current.realTopHolders()
                        );
                    }
                    SavedChipSnapshot previous = chipSnapshots.get(address);
                    if (previous == null) previous = loadSnapshotFromDisk(address);

                    List<AnomalyEvent> detected = compareSnapshots(address, symbol, price, previous, current, whaleDeltaSupplyPctThreshold);
                    events.addAll(detected);
                    chipSnapshots.put(address, current);
                    saveSnapshotToDisk(address, current);

                    long hDelta = previous == null || previous.holderCount() <= 0 || current.holderCount() <= 0
                        ? 0 : current.holderCount() - previous.holderCount();
                    double alphaDelta = previous == null ? 0.0 : current.binanceAlphaPercent() - previous.binanceAlphaPercent();
                    double topDelta = previous == null ? 0.0 : current.top10RealPercent() - previous.top10RealPercent();
                    String badge;
                    if (!detected.isEmpty()) {
                        badge = "❗ " + detected.get(0).category();
                    } else if (current.top10RealPercent() >= 55.0) {
                        badge = String.format(Locale.ROOT, "⚠ 外部控盘 %.1f%%", current.top10RealPercent());
                    } else if (current.binanceAlphaPercent() >= 30.0) {
                        badge = String.format(Locale.ROOT, "★ 站内高沉淀 %.1f%%", current.binanceAlphaPercent());
                    } else if (previous == null) {
                        badge = "✓ 已建筹码基准";
                    } else {
                        badge = "✓ 筹码平稳";
                    }
                    ChipSummary sum = new ChipSummary(
                        address, symbol, price,
                        current.holderCount(), hDelta,
                        current.binanceAlphaPercent(), alphaDelta,
                        current.top10RealPercent(), topDelta,
                        current.creatorPercent(), badge,
                        LocalDateTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss"))
                    );
                    latestSummaries.put(address, sum);
                }
                Thread.sleep(320);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception ignored) {}
        }

        for (AnomalyEvent ev : events) persistEvent(ev);
        return events;
    }

    private SavedChipSnapshot fetchGoPlusChipSnapshot(String address, Map<?, ?> marketToken) throws Exception {
        String url = "https://api.gopluslabs.io/api/v1/token_security/56?contract_addresses=" + address;
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(18))
            .header("Accept", "application/json")
            .header("User-Agent", "Mozilla/5.0 AlphaBSCMonitor/4.8")
            .GET().build();
        HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 200) return null;
        Map<?, ?> root = AlphaMonitor.map(new AlphaMonitor.Json(resp.body()).parse());
        if (!"1".equals(AlphaMonitor.str(root.get("code")))) return null;
        Map<?, ?> resMap = root.get("result") instanceof Map<?, ?> m ? m : Map.of();
        Map<?, ?> item = resMap.get(address) instanceof Map<?, ?> m ? m : Map.of();
        if (item.isEmpty()) {
            for (var e : resMap.entrySet()) {
                if (address.equalsIgnoreCase(String.valueOf(e.getKey())) && e.getValue() instanceof Map<?, ?> m) {
                    item = m;
                    break;
                }
            }
        }
        if (item.isEmpty()) return null;

        long holderCount = (long) AlphaMonitor.num(item.get("holder_count"));
        if (holderCount <= 0) holderCount = (long) AlphaMonitor.num(marketToken.get("holders"));

        String creatorAddr = AlphaMonitor.str(item.get("creator_address")).toLowerCase(Locale.ROOT);
        BigDecimal creatorBal = parseDecimal(AlphaMonitor.str(item.get("creator_balance")));
        double creatorPct = parseRatioPercent(AlphaMonitor.str(item.get("creator_percent")));

        Set<String> lpAddresses = new HashSet<>(V4_POOL_VAULTS);
        if (item.get("lp_holders") instanceof List<?> lpList) {
            for (Object o : lpList) {
                if (o instanceof Map<?, ?> m) {
                    String a = AlphaMonitor.str(m.get("address")).toLowerCase(Locale.ROOT);
                    if (a.startsWith("0x")) lpAddresses.add(a);
                }
            }
        }
        String dexPair = AlphaMonitor.str(marketToken.get("pairAddress")).toLowerCase(Locale.ROOT);
        if (dexPair.startsWith("0x")) lpAddresses.add(dexPair);

        Map<String, HolderEntry> realHolders = new LinkedHashMap<>();
        double realTop10Sum = 0.0;
        double alphaCustodyPct = 0.0;

        if (item.get("holders") instanceof List<?> rows) {
            for (Object element : rows) {
                if (!(element instanceof Map<?, ?> row)) continue;
                String owner = AlphaMonitor.str(row.get("address")).toLowerCase(Locale.ROOT);
                if (!owner.matches("0x[0-9a-f]{40}")) continue;
                String tag = AlphaMonitor.str(row.get("tag"));
                boolean isContract = "1".equals(AlphaMonitor.str(row.get("is_contract")));
                boolean isLocked = "1".equals(AlphaMonitor.str(row.get("is_locked")));
                BigDecimal bal = parseDecimal(AlphaMonitor.str(row.get("balance")));
                double pct = parseRatioPercent(AlphaMonitor.str(row.get("percent")));

                if (BINANCE_ALPHA_CUSTODY.equals(owner)) {
                    alphaCustodyPct = pct;
                    continue; // Tracked separately as Binance Alpha 2.0 retail custody!
                }

                String tagLower = tag.toLowerCase(Locale.ROOT);
                boolean isExcludedPoolOrCex = BURN_ADDRESSES.contains(owner)
                    || lpAddresses.contains(owner)
                    || CEX_CUSTODY_WALLETS.contains(owner)
                    || isLocked
                    || tagLower.contains("burn")
                    || tagLower.contains("dead")
                    || tagLower.contains("null")
                    || tagLower.contains("pancake")
                    || tagLower.contains("uniswap")
                    || tagLower.contains("liquidity")
                    || tagLower.contains("locker")
                    || tagLower.contains("pinklock")
                    || tagLower.contains("binance")
                    || tagLower.contains("bybit")
                    || tagLower.contains("gate")
                    || tagLower.contains("kucoin")
                    || tagLower.contains("mexc");

                if (!isExcludedPoolOrCex) {
                    String enrichedTag = KNOWN_ENTITY_LABELS.getOrDefault(owner, tag);
                    realHolders.put(owner, new HolderEntry(owner, bal, pct, isContract, isLocked, enrichedTag));
                    if (Double.isFinite(pct) && pct > 0) realTop10Sum += pct;
                }
            }
        }
        return new SavedChipSnapshot(
            System.currentTimeMillis(),
            holderCount,
            Math.min(100.0, alphaCustodyPct),
            Math.min(100.0, realTop10Sum),
            creatorAddr,
            creatorBal,
            Double.isFinite(creatorPct) ? creatorPct : 0.0,
            realHolders
        );
    }

    private List<AnomalyEvent> compareSnapshots(
        String address,
        String symbol,
        double price,
        SavedChipSnapshot prev,
        SavedChipSnapshot curr,
        double minSupplyDeltaPct
    ) {
        if (prev == null) return List.of();
        List<AnomalyEvent> out = new ArrayList<>();
        String nowStr = LocalDateTime.now().format(TS_FMT);
        double threshold = Math.max(0.1, minSupplyDeltaPct);

        // 1. Creator / Dev sell-off check
        if (curr.creatorAddress().matches("0x[0-9a-f]{40}") && prev.creatorBalance().signum() > 0) {
            BigDecimal diff = curr.creatorBalance().subtract(prev.creatorBalance());
            if (diff.signum() < 0) {
                double dropRatio = diff.abs().divide(prev.creatorBalance(), 4, RoundingMode.HALF_UP).doubleValue() * 100.0;
                double supplyDrop = Math.max(0, prev.creatorPercent() - curr.creatorPercent());
                if (dropRatio >= 15.0 && (supplyDrop >= 0.1 || prev.creatorPercent() >= 0.5)) {
                    out.add(new AnomalyEvent(
                        nowStr, symbol, address, "Dev创建者减持",
                        String.format(Locale.ROOT, "-%.1f%% 仓位", dropRatio),
                        String.format(Locale.ROOT, "创建者 %s 减持 %.1f%%（占总量 %.2f%% -> %.2f%%）",
                            AlphaMonitor.shortAddress(curr.creatorAddress()), dropRatio, prev.creatorPercent(), curr.creatorPercent()),
                        curr.creatorAddress()
                    ));
                }
            }
        }

        // 2. Individual real external Top-10 holder dump / accumulation / new whale entry
        for (var entry : curr.realTopHolders().entrySet()) {
            String holderAddr = entry.getKey();
            HolderEntry nowH = entry.getValue();
            HolderEntry oldH = prev.realTopHolders().get(holderAddr);
            String who = nowH.tag().isEmpty() ? AlphaMonitor.shortAddress(holderAddr)
                : AlphaMonitor.shortAddress(holderAddr) + "[" + nowH.tag() + "]";
            if (oldH == null) {
                if (nowH.supplyPercent() >= Math.max(1.2, threshold * 2)) {
                    out.add(new AnomalyEvent(
                        nowStr, symbol, address, "新巨鲸空降前十",
                        String.format(Locale.ROOT, "占总量 %.2f%%", nowH.supplyPercent()),
                        String.format(Locale.ROOT, "外部大户 %s 进入真实前 10，持仓占总量 %.2f%%", who, nowH.supplyPercent()),
                        holderAddr
                    ));
                }
            } else {
                double pctDiff = nowH.supplyPercent() - oldH.supplyPercent();
                if (pctDiff <= -threshold) {
                    double selfDrop = oldH.supplyPercent() > 0 ? (-pctDiff / oldH.supplyPercent()) * 100.0 : 0;
                    if (selfDrop >= 15.0 || -pctDiff >= threshold * 1.5) {
                        out.add(new AnomalyEvent(
                            nowStr, symbol, address, "前十大户减持",
                            String.format(Locale.ROOT, "%.2f%% 总量", pctDiff),
                            String.format(Locale.ROOT, "外部大户 %s 占比由 %.2f%% 降至 %.2f%%（减仓 %.1f%%）",
                                who, oldH.supplyPercent(), nowH.supplyPercent(), selfDrop),
                            holderAddr
                        ));
                    }
                } else if (pctDiff >= threshold) {
                    out.add(new AnomalyEvent(
                        nowStr, symbol, address, "前十大户加仓",
                        String.format(Locale.ROOT, "+%.2f%% 总量", pctDiff),
                        String.format(Locale.ROOT, "外部大户 %s 占比由 %.2f%% 升至 %.2f%%",
                            who, oldH.supplyPercent(), nowH.supplyPercent()),
                        holderAddr
                    ));
                }
            }
        }

        for (var oldEntry : prev.realTopHolders().entrySet()) {
            String holderAddr = oldEntry.getKey();
            HolderEntry oldH = oldEntry.getValue();
            if (!curr.realTopHolders().containsKey(holderAddr) && oldH.supplyPercent() >= Math.max(1.5, threshold * 2)) {
                out.add(new AnomalyEvent(
                    nowStr, symbol, address, "大户退出前十",
                    String.format(Locale.ROOT, "原占 %.2f%%", oldH.supplyPercent()),
                    String.format(Locale.ROOT, "原占比 %.2f%% 的外部大户 %s 已退出前 10 榜单（疑似减持或分仓）",
                        oldH.supplyPercent(), AlphaMonitor.shortAddress(holderAddr)),
                    holderAddr
                ));
            }
        }

        // 3. Aggregate External Whale Top-10 concentration shift
        double totalShift = curr.top10RealPercent() - prev.top10RealPercent();
        if (Math.abs(totalShift) >= Math.max(2.0, threshold * 3)) {
            String kind = totalShift > 0 ? "外部大户集中吸筹" : "外部前十筹码派发";
            out.add(new AnomalyEvent(
                nowStr, symbol, address, kind,
                String.format(Locale.ROOT, "%+.2f%%", totalShift),
                String.format(Locale.ROOT, "剔除交易所/V4金库后的外部前 10 控盘率由 %.2f%% 变为 %.2f%%",
                    prev.top10RealPercent(), curr.top10RealPercent()),
                address
            ));
        }
        return out;
    }

    /**
     * Scans recent blocks on BSC RPC for large single token transfers & 1-to-many wallet splitting on priority contracts.
     */
    synchronized List<AnomalyEvent> scanOnChainWhaleTransfers(
        String configuredRpc,
        List<String> priorityContracts,
        Map<String, Map<?, ?>> tokenDataMap,
        double minWhaleUsd
    ) {
        if (priorityContracts.isEmpty() || configuredRpc == null || configuredRpc.isBlank()) return List.of();
        List<String> targets = priorityContracts.subList(0, Math.min(10, priorityContracts.size()));
        List<AnomalyEvent> events = new ArrayList<>();

        try {
            ensureRpc(configuredRpc);
            if (logsDisabledOnNode) return List.of();

            var heightResp = web3.ethBlockNumber().send();
            if (heightResp.hasError()) return List.of();
            BigInteger latest = heightResp.getBlockNumber().subtract(BigInteger.TWO);
            if (latest.signum() <= 0) return List.of();

            String scopeKey = "global_whale_cursor";
            BigInteger prevCursor = whaleScanCursors.get(scopeKey);
            if (prevCursor == null) {
                whaleScanCursors.put(scopeKey, latest);
                return List.of();
            }
            BigInteger fromBlock = prevCursor.add(BigInteger.ONE);
            if (fromBlock.compareTo(latest) > 0) return List.of();
            if (latest.subtract(fromBlock).compareTo(BigInteger.valueOf(25)) > 0) {
                fromBlock = latest.subtract(BigInteger.valueOf(25));
            }

            Map<String, Object> filter = Map.of(
                "fromBlock", "0x" + fromBlock.toString(16),
                "toBlock", "0x" + latest.toString(16),
                "address", targets,
                "topics", List.of(TRANSFER_TOPIC)
            );
            EthLog ethLog = new Request<>("eth_getLogs", List.of(filter), rpcService, EthLog.class).send();
            if (ethLog.hasError()) {
                String msg = ethLog.getError().getMessage();
                String low = msg == null ? "" : msg.toLowerCase(Locale.ROOT);
                if (low.contains("limit exceeded") || low.contains("disabled") || low.contains("not supported")) {
                    logsDisabledOnNode = true;
                }
                return List.of();
            }
            whaleScanCursors.put(scopeKey, latest);

            record SplitKey(String token, String actor) {}
            Map<SplitKey, Set<String>> senderRecipients = new HashMap<>();
            Map<SplitKey, Double> senderTotalUsd = new HashMap<>();
            Map<SplitKey, String> senderSampleHash = new HashMap<>();

            String nowStr = LocalDateTime.now().format(TS_FMT);
            for (EthLog.LogResult<?> item : ethLog.getLogs()) {
                if (!(item.get() instanceof Log log) || log.isRemoved()) continue;
                if (log.getTopics() == null || log.getTopics().size() < 3 || log.getData() == null || !log.getData().matches("0x[0-9a-fA-F]{64}"))
                    continue;
                String tokenAddr = log.getAddress().toLowerCase(Locale.ROOT);
                Map<?, ?> tokenInfo = tokenDataMap.get(tokenAddr);
                if (tokenInfo == null) continue;
                double price = AlphaMonitor.num(tokenInfo.get("price"));
                if (!(price > 0)) continue;
                String symbol = AlphaMonitor.str(tokenInfo.get("symbol"));
                String pairAddr = AlphaMonitor.str(tokenInfo.get("pairAddress")).toLowerCase(Locale.ROOT);

                int dec = resolveDecimals(tokenAddr, tokenInfo);
                if (dec < 0) continue;
                BigDecimal amount = new BigDecimal(new BigInteger(log.getData().substring(2), 16)).movePointLeft(dec);
                double usdVal = amount.doubleValue() * price;
                if (!(Double.isFinite(usdVal) && usdVal > 0)) continue;

                String from = "0x" + log.getTopics().get(1).substring(26).toLowerCase(Locale.ROOT);
                String to = "0x" + log.getTopics().get(2).substring(26).toLowerCase(Locale.ROOT);
                String txHash = log.getTransactionHash();

                boolean fromPool = AddressTracker.KNOWN_ROUTERS.containsKey(from) || V4_POOL_VAULTS.contains(from) || (!pairAddr.isEmpty() && pairAddr.equals(from));
                boolean toPool = AddressTracker.KNOWN_ROUTERS.containsKey(to) || V4_POOL_VAULTS.contains(to) || (!pairAddr.isEmpty() && pairAddr.equals(to));

                if (usdVal >= minWhaleUsd) {
                    String dedup = txHash + ":" + log.getLogIndex();
                    if (seenWhaleEvents.add(dedup)) {
                        String kind;
                        if (BINANCE_ALPHA_CUSTODY.equals(to)) kind = "币安站内大单买入";
                        else if (BINANCE_ALPHA_CUSTODY.equals(from)) kind = "币安站内大单卖出";
                        else if (toPool) kind = "巨鲸链上砸盘";
                        else if (fromPool) kind = "巨鲸链上吸筹";
                        else kind = "巨鲸大额转仓";

                        String fromTag = KNOWN_ENTITY_LABELS.getOrDefault(from, AlphaMonitor.shortAddress(from));
                        String toTag = KNOWN_ENTITY_LABELS.getOrDefault(to, AlphaMonitor.shortAddress(to));
                        events.add(new AnomalyEvent(
                            nowStr, symbol, tokenAddr, kind,
                            "$" + AlphaMonitor.compact(usdVal),
                            String.format(Locale.ROOT, "%s -> %s 转移 %s %s（约 $%s）",
                                fromTag, toTag, AlphaMonitor.compactAmount(amount), symbol, AlphaMonitor.compact(usdVal)),
                            txHash
                        ));
                    }
                }

                if (!fromPool && !toPool && !CEX_CUSTODY_WALLETS.contains(from) && !BURN_ADDRESSES.contains(from) && !BURN_ADDRESSES.contains(to) && usdVal >= 200) {
                    SplitKey sk = new SplitKey(tokenAddr, from);
                    senderRecipients.computeIfAbsent(sk, k -> new HashSet<>()).add(to);
                    senderTotalUsd.merge(sk, usdVal, Double::sum);
                    senderSampleHash.putIfAbsent(sk, txHash);
                }
            }

            for (var entry : senderRecipients.entrySet()) {
                Set<String> recipients = entry.getValue();
                double sumUsd = senderTotalUsd.getOrDefault(entry.getKey(), 0.0);
                if (recipients.size() >= 3 && sumUsd >= Math.max(2_000, minWhaleUsd * 0.3)) {
                    String tokenAddr = entry.getKey().token();
                    String sender = entry.getKey().actor();
                    String dedup = "split:" + tokenAddr + ":" + sender + ":" + latest.divide(BigInteger.TEN);
                    if (seenWhaleEvents.add(dedup)) {
                        String symbol = AlphaMonitor.str(tokenDataMap.getOrDefault(tokenAddr, Map.of()).get("symbol"));
                        events.add(new AnomalyEvent(
                            nowStr, symbol, tokenAddr, "庄家一拆多分仓",
                            recipients.size() + " 地址 / $" + AlphaMonitor.compact(sumUsd),
                            String.format(Locale.ROOT, "地址 %s 短时将 %s 分发给 %d 个不同钱包，合计约 $%s（疑似分仓洗盘/老鼠仓）",
                                AlphaMonitor.shortAddress(sender), symbol, recipients.size(), AlphaMonitor.compact(sumUsd)),
                            senderSampleHash.getOrDefault(entry.getKey(), sender)
                        ));
                    }
                }
            }
        } catch (Exception ignored) {}

        for (AnomalyEvent ev : events) persistEvent(ev);
        return events;
    }

    /**
     * Read-only wallet position guardian: monitors token balance deltas & liquidity drain for any BSC address.
     */
    synchronized List<AnomalyEvent> scanGuardedWallet(
        String walletAddress,
        String configuredRpc,
        Collection<String> watchedContracts,
        Map<String, Map<?, ?>> tokenDataMap
    ) {
        if (walletAddress == null || !walletAddress.toLowerCase(Locale.ROOT).matches("0x[0-9a-f]{40}")) return List.of();
        String wallet = walletAddress.toLowerCase(Locale.ROOT);
        boolean firstRunForWallet = !wallet.equals(lastGuardedWallet);
        if (firstRunForWallet) {
            guardedBalances.clear();
            lastGuardedWallet = wallet;
        }

        String endpoint = (configuredRpc != null && AlphaMonitor.validRpc(configuredRpc)) ? configuredRpc : PUBLIC_BSC_RPC;
        List<AnomalyEvent> events = new ArrayList<>();
        String nowStr = LocalDateTime.now().format(TS_FMT);

        Set<String> checkTokens = new LinkedHashSet<>(watchedContracts);
        checkTokens.addAll(guardedBalances.keySet());
        if (checkTokens.isEmpty()) return List.of();

        try {
            ensureRpc(endpoint);
            int checked = 0;
            for (String rawToken : checkTokens) {
                if (checked >= 40) break;
                String tokenAddr = rawToken.toLowerCase(Locale.ROOT);
                if (!tokenAddr.matches("0x[0-9a-f]{40}")) continue;
                Map<?, ?> tokenInfo = tokenDataMap.getOrDefault(tokenAddr, Map.of());
                int dec = resolveDecimals(tokenAddr, tokenInfo);
                if (dec < 0) continue;

                BigDecimal bal = callBalanceOf(tokenAddr, wallet, dec);
                if (bal == null) continue;
                checked++;

                double price = AlphaMonitor.num(tokenInfo.get("price"));
                double liq = AlphaMonitor.num(tokenInfo.get("liquidity"));
                String symbol = AlphaMonitor.str(tokenInfo.get("symbol"));
                if (symbol.isEmpty()) symbol = AlphaMonitor.shortAddress(tokenAddr);

                GuardedHoldState prev = guardedBalances.get(tokenAddr);
                if (prev == null) {
                    if (bal.signum() > 0 || watchedContracts.contains(tokenAddr)) {
                        guardedBalances.put(tokenAddr, new GuardedHoldState(bal, liq, price));
                    }
                    continue;
                }

                BigDecimal delta = bal.subtract(prev.balance());
                if (delta.abs().compareTo(new BigDecimal("0.000001")) > 0) {
                    boolean meaningful = prev.balance().signum() == 0
                        || delta.abs().divide(prev.balance(), 6, RoundingMode.HALF_UP).doubleValue() >= 0.0005;
                    if (meaningful && !firstRunForWallet) {
                        String dir = delta.signum() > 0 ? "持仓增加" : "持仓减少";
                        double deltaUsd = price > 0 ? delta.abs().doubleValue() * price : 0;
                        events.add(new AnomalyEvent(
                            nowStr, symbol, tokenAddr, "守护钱包" + dir,
                            (delta.signum() > 0 ? "+" : "-") + AlphaMonitor.compactAmount(delta.abs()),
                            String.format(Locale.ROOT, "钱包 %s 的 %s 余额由 %s 变为 %s%s",
                                AlphaMonitor.shortAddress(wallet), symbol,
                                AlphaMonitor.compactAmount(prev.balance()), AlphaMonitor.compactAmount(bal),
                                deltaUsd > 0.01 ? String.format(Locale.ROOT, "（变动约 $%,.2f）", deltaUsd) : ""),
                            wallet
                        ));
                    }
                }

                double heldUsd = price > 0 ? bal.doubleValue() * price : 0;
                double nextPeakLiq = Math.max(prev.peakLiquidityUsd(), liq);
                if (bal.signum() > 0 && (heldUsd >= 5.0 || price == 0) && prev.peakLiquidityUsd() > 10_000 && liq > 0 && liq < prev.peakLiquidityUsd() * 0.75) {
                    double drainPct = 100.0 * (1.0 - liq / prev.peakLiquidityUsd());
                    events.add(new AnomalyEvent(
                        nowStr, symbol, tokenAddr, "持仓币池子抽水",
                        String.format(Locale.ROOT, "-%.1f%% 流动性", drainPct),
                        String.format(Locale.ROOT, "当前持有 %s %s，其池子流动性由 $%s 降至 $%s（回撤 %.1f%%）",
                            AlphaMonitor.compactAmount(bal), symbol,
                            AlphaMonitor.compact(prev.peakLiquidityUsd()), AlphaMonitor.compact(liq), drainPct),
                        tokenAddr
                    ));
                    nextPeakLiq = liq;
                }
                guardedBalances.put(tokenAddr, new GuardedHoldState(bal, nextPeakLiq, price));
            }
        } catch (Exception ignored) {}

        for (AnomalyEvent ev : events) persistEvent(ev);
        return events;
    }

    private BigDecimal callBalanceOf(String tokenAddr, String holderAddr, int decimals) {
        try {
            String callData = "0x70a08231" + "0".repeat(24) + holderAddr.toLowerCase(Locale.ROOT).substring(2);
            EthCall call = web3.ethCall(
                Transaction.createEthCallTransaction(holderAddr, tokenAddr, callData),
                DefaultBlockParameterName.LATEST
            ).send();
            if (call.hasError() || call.getValue() == null || call.getValue().length() < 66) return null;
            return new BigDecimal(new BigInteger(call.getValue().substring(2, 66), 16)).movePointLeft(decimals);
        } catch (Exception e) {
            return null;
        }
    }

    private BigDecimal resolveTotalSupply(String tokenAddr, int decimals, Map<?, ?> tokenInfo) {
        BigDecimal cached = totalSupplyCache.get(tokenAddr);
        if (cached != null && cached.signum() > 0) return cached;
        BigDecimal supplied = parseDecimal(AlphaMonitor.str(tokenInfo.get("totalSupply")));
        if (supplied.signum() > 0) {
            totalSupplyCache.put(tokenAddr, supplied);
            return supplied;
        }
        try {
            EthCall call = web3.ethCall(
                Transaction.createEthCallTransaction(null, tokenAddr, "0x18160ddd"),
                DefaultBlockParameterName.LATEST
            ).send();
            if (!call.hasError() && call.getValue() != null && call.getValue().length() >= 66) {
                BigDecimal total = new BigDecimal(new BigInteger(call.getValue().substring(2, 66), 16)).movePointLeft(decimals);
                if (total.signum() > 0) {
                    totalSupplyCache.put(tokenAddr, total);
                    return total;
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    private int resolveDecimals(String tokenAddr, Map<?, ?> tokenInfo) {
        Integer cached = decimalsCache.get(tokenAddr);
        if (cached != null) return cached;
        String supplied = AlphaMonitor.str(tokenInfo.get("decimals"));
        if (!supplied.isEmpty()) {
            try {
                int d = Integer.parseInt(supplied);
                if (d >= 0 && d <= 36) { decimalsCache.put(tokenAddr, d); return d; }
            } catch (NumberFormatException ignored) {}
        }
        try {
            EthCall call = web3.ethCall(
                Transaction.createEthCallTransaction(null, tokenAddr, "0x313ce567"),
                DefaultBlockParameterName.LATEST
            ).send();
            if (!call.hasError() && call.getValue() != null && call.getValue().length() >= 66) {
                int d = new BigInteger(call.getValue().substring(2, 66), 16).intValueExact();
                if (d >= 0 && d <= 36) { decimalsCache.put(tokenAddr, d); return d; }
            }
        } catch (Exception ignored) {}
        return 18;
    }

    private void ensureRpc(String endpoint) throws Exception {
        if (web3 != null && endpoint.equals(activeRpc)) return;
        close();
        activeRpc = endpoint;
        logsDisabledOnNode = PUBLIC_BSC_RPC.equalsIgnoreCase(endpoint);
        rpcService = PUBLIC_BSC_RPC.equalsIgnoreCase(endpoint) ? new HttpService(endpoint) : ChainTrader.connect(endpoint);
        web3 = Web3j.build(rpcService);
    }

    private void saveSnapshotToDisk(String address, SavedChipSnapshot snap) {
        try {
            Files.createDirectories(detailDir);
            Path file = detailDir.resolve("chip-snap-v48-" + address + ".tsv");
            StringBuilder sb = new StringBuilder();
            sb.append("meta\t").append(snap.timestampMs()).append('\t')
              .append(snap.holderCount()).append('\t')
              .append(snap.binanceAlphaPercent()).append('\t')
              .append(snap.top10RealPercent()).append('\t')
              .append(snap.creatorAddress()).append('\t')
              .append(snap.creatorBalance().toPlainString()).append('\t')
              .append(snap.creatorPercent()).append('\n');
            for (HolderEntry h : snap.realTopHolders().values()) {
                sb.append("holder\t").append(h.address()).append('\t')
                  .append(h.balance().toPlainString()).append('\t')
                  .append(h.supplyPercent()).append('\t')
                  .append(h.contract() ? "1" : "0").append('\t')
                  .append(h.tag().replace('\t', ' ')).append('\n');
            }
            Files.writeString(file, sb.toString(), StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        } catch (Exception ignored) {}
    }

    private SavedChipSnapshot loadSnapshotFromDisk(String address) {
        Path file = detailDir.resolve("chip-snap-v48-" + address + ".tsv");
        if (!Files.exists(file)) return null;
        try {
            long ts = 0, hCount = 0;
            double alphaPct = 0, top10Pct = 0, creatorPct = 0;
            String creatorAddr = "";
            BigDecimal creatorBal = BigDecimal.ZERO;
            Map<String, HolderEntry> holders = new LinkedHashMap<>();
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String[] p = line.split("\t", -1);
                if (p.length >= 8 && "meta".equals(p[0])) {
                    ts = Long.parseLong(p[1]);
                    hCount = Long.parseLong(p[2]);
                    alphaPct = Double.parseDouble(p[3]);
                    top10Pct = Double.parseDouble(p[4]);
                    creatorAddr = p[5];
                    creatorBal = parseDecimal(p[6]);
                    creatorPct = Double.parseDouble(p[7]);
                } else if (p.length >= 6 && "holder".equals(p[0])) {
                    holders.put(p[1], new HolderEntry(p[1], parseDecimal(p[2]), Double.parseDouble(p[3]), "1".equals(p[4]), false, p[5]));
                }
            }
            return ts > 0 ? new SavedChipSnapshot(ts, hCount, alphaPct, top10Pct, creatorAddr, creatorBal, creatorPct, holders) : null;
        } catch (Exception e) {
            return null;
        }
    }

    synchronized void persistEvent(AnomalyEvent ev) {
        try {
            Files.createDirectories(anomalyCsv.getParent());
            boolean fresh = !Files.exists(anomalyCsv);
            try (BufferedWriter out = Files.newBufferedWriter(anomalyCsv, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
                if (fresh) out.write("time,symbol,contract,category,magnitude,detail,ref_target\n");
                out.write(AlphaMonitor.csv(ev.time()) + "," + AlphaMonitor.csv(ev.symbol()) + ","
                    + AlphaMonitor.csv(ev.contractAddress()) + "," + AlphaMonitor.csv(ev.category()) + ","
                    + AlphaMonitor.csv(ev.magnitude()) + "," + AlphaMonitor.csv(ev.detail()) + ","
                    + AlphaMonitor.csv(ev.refTarget()) + "\n");
            }
        } catch (IOException ignored) {}
    }

    private static BigDecimal parseDecimal(String s) {
        if (s == null || s.isBlank()) return BigDecimal.ZERO;
        try { return new BigDecimal(s.trim()); } catch (Exception e) { return BigDecimal.ZERO; }
    }

    private static double parseRatioPercent(String s) {
        if (s == null || s.isBlank()) return 0.0;
        try {
            double v = Double.parseDouble(s.trim());
            if (!Double.isFinite(v) || v < 0) return 0.0;
            return v <= 1.0 ? v * 100.0 : v;
        } catch (Exception e) { return 0.0; }
    }

    @Override
    public synchronized void close() {
        if (web3 != null) { web3.shutdown(); web3 = null; }
        if (rpcService != null) { try { rpcService.close(); } catch (Exception ignored) {} rpcService = null; }
    }
}
