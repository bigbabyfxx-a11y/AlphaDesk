import java.net.ProxySelector;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

final class MarketExtras {
    private static final HttpClient HTTP = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(8))
        .proxy(ProxySelector.getDefault())
        .build();
    private static final Map<String, TokenSecurity> SECURITY_CACHE = new ConcurrentHashMap<>();

    record DexCheck(boolean found, double priceUsd, double liquidityUsd, double volume24h,
                    double change5m, double change1h, String dexId, String pairAddress) {}

    record TokenSecurity(
        boolean verified,
        boolean openSource,
        boolean mintable,
        boolean proxy,
        boolean honeypot,
        boolean cannotBuy,
        boolean cannotSellAll,
        boolean transferPausable,
        boolean blacklisted,
        boolean slippageModifiable,
        double buyTaxPercent,
        double sellTaxPercent,
        long checkedAtMs
    ) {
        boolean hasTransferTax() {
            return (Double.isFinite(buyTaxPercent) && buyTaxPercent > 0.05)
                || (Double.isFinite(sellTaxPercent) && sellTaxPercent > 0.05);
        }

        boolean isHighDanger() {
            return honeypot || cannotBuy || cannotSellAll;
        }

        String badge() {
            if (!verified) return "? 待核验";
            if (honeypot) return "! 蜜罐高危";
            if (cannotSellAll) return "! 禁全卖";
            if (mintable) return "! 可增发";
            if (Double.isFinite(sellTaxPercent) && sellTaxPercent >= 10.0)
                return String.format(Locale.ROOT, "! 高税 %.0f%%", sellTaxPercent);
            if (Double.isFinite(buyTaxPercent) && buyTaxPercent >= 10.0)
                return String.format(Locale.ROOT, "! 买税 %.0f%%", buyTaxPercent);
            if (proxy) return "? 可升级";
            if (openSource) {
                if (hasTransferTax()) {
                    double maxTax = Math.max(
                        Double.isFinite(buyTaxPercent) ? buyTaxPercent : 0,
                        Double.isFinite(sellTaxPercent) ? sellTaxPercent : 0
                    );
                    return String.format(Locale.ROOT, "✓ 税%.1f%%", maxTax);
                }
                return "✓ 未检出";
            }
            return "? 待核验";
        }

        String tradeBlockReason(double maxTaxPercent, boolean blockMintable) {
            if (!verified) return "";
            if (honeypot) return "GoPlus 检出蜜罐合约（is_honeypot）";
            if (cannotBuy) return "GoPlus 检出合约限制买入（cannot_buy）";
            if (cannotSellAll) return "GoPlus 检出无法全额卖出（cannot_sell_all）";
            if (blockMintable && mintable) return "合约存在增发权限（is_mintable），已按风控拦截";
            if (Double.isFinite(buyTaxPercent) && buyTaxPercent > maxTaxPercent)
                return String.format(Locale.ROOT, "买入税 %.2f%% 超过允许上限 %.2f%%", buyTaxPercent, maxTaxPercent);
            if (Double.isFinite(sellTaxPercent) && sellTaxPercent > maxTaxPercent)
                return String.format(Locale.ROOT, "卖出税 %.2f%% 超过允许上限 %.2f%%", sellTaxPercent, maxTaxPercent);
            return "";
        }

        String summaryText() {
            if (!verified) return "安全筛查：待核验（GoPlus 暂未返回确定结果）";
            List<String> flags = new ArrayList<>();
            flags.add(openSource ? "开源" : "未开源");
            if (honeypot) flags.add("❗蜜罐");
            if (cannotSellAll) flags.add("❗限制全卖");
            if (mintable) flags.add("❗可增发");
            if (proxy) flags.add("代理可升级");
            if (transferPausable) flags.add("可暂停转账");
            if (blacklisted) flags.add("含黑名单逻辑");
            if (slippageModifiable) flags.add("可改税率");
            String buyTax = Double.isFinite(buyTaxPercent) ? String.format(Locale.ROOT, "%.2f%%", buyTaxPercent) : "未知";
            String sellTax = Double.isFinite(sellTaxPercent) ? String.format(Locale.ROOT, "%.2f%%", sellTaxPercent) : "未知";
            return "安全：" + String.join(" / ", flags) + " · 买税 " + buyTax + " · 卖税 " + sellTax;
        }
    }

    static Map<String, Map<String, Object>> customQuotes(Collection<String> addresses) throws Exception {
        Map<String, Map<String, Object>> result = new HashMap<>();
        List<String> all = new ArrayList<>(addresses);
        for (int from = 0; from < all.size(); from += 30) {
            String path = String.join(",", all.subList(from, Math.min(from + 30, all.size())));
            Object response = get("https://api.dexscreener.com/tokens/v1/bsc/" + path);
            if (!(response instanceof List<?> pairs)) throw new IllegalStateException("自选币行情格式错误。");
            for (Object item : pairs) {
                Map<?, ?> pair = AlphaMonitor.map(item);
                if (!"bsc".equalsIgnoreCase(AlphaMonitor.str(pair.get("chainId")))) continue;
                Map<?, ?> base = pair.get("baseToken") instanceof Map<?, ?> m ? m : Map.of();
                String address = AlphaMonitor.str(base.get("address")).toLowerCase(Locale.ROOT);
                if (!addresses.contains(address)) continue;
                double price = AlphaMonitor.num(pair.get("priceUsd"));
                Map<?, ?> liquidity = pair.get("liquidity") instanceof Map<?, ?> m ? m : Map.of();
                double liq = AlphaMonitor.num(liquidity.get("usd"));
                if (!(price > 0) || !(liq > 0)) continue;
                Map<String, Object> previous = result.get(address);
                if (previous != null && AlphaMonitor.num(previous.get("liquidity")) >= liq) continue;
                Map<?, ?> volume = pair.get("volume") instanceof Map<?, ?> m ? m : Map.of();
                Map<?, ?> changes = pair.get("priceChange") instanceof Map<?, ?> m ? m : Map.of();
                Map<String, Object> token = new HashMap<>();
                token.put("contractAddress", address);
                token.put("symbol", AlphaMonitor.str(base.get("symbol")));
                token.put("name", AlphaMonitor.str(base.get("name")));
                token.put("price", price);
                token.put("liquidity", liq);
                token.put("volume24h", AlphaMonitor.num(volume.get("h24")));
                token.put("percentChange24h", AlphaMonitor.num(changes.get("h24")));
                token.put("percentChange1hDex", AlphaMonitor.num(changes.get("h1")));
                token.put("marketCap", AlphaMonitor.num(pair.get("marketCap")));
                token.put("fdv", AlphaMonitor.num(pair.get("fdv")));
                token.put("pairAddress", AlphaMonitor.str(pair.get("pairAddress")));
                token.put("source", "DEX Screener · " + AlphaMonitor.str(pair.get("dexId")));
                result.put(address, token);
            }
        }
        return result;
    }

    static DexCheck checkDexPool(String contractAddress) {
        String target = contractAddress.toLowerCase(Locale.ROOT);
        try {
            Object response = get("https://api.dexscreener.com/tokens/v1/bsc/" + target);
            if (!(response instanceof List<?> pairs)) return new DexCheck(false, 0, 0, 0, 0, 0, "", "");
            DexCheck best = null;
            for (Object item : pairs) {
                Map<?, ?> pair = AlphaMonitor.map(item);
                if (!"bsc".equalsIgnoreCase(AlphaMonitor.str(pair.get("chainId")))) continue;
                Map<?, ?> base = pair.get("baseToken") instanceof Map<?, ?> m ? m : Map.of();
                if (!target.equals(AlphaMonitor.str(base.get("address")).toLowerCase(Locale.ROOT))) continue;
                double price = AlphaMonitor.num(pair.get("priceUsd"));
                Map<?, ?> liquidity = pair.get("liquidity") instanceof Map<?, ?> m ? m : Map.of();
                double liq = AlphaMonitor.num(liquidity.get("usd"));
                if (!(price > 0) || !(liq > 0)) continue;
                if (best != null && best.liquidityUsd() >= liq) continue;
                Map<?, ?> volume = pair.get("volume") instanceof Map<?, ?> m ? m : Map.of();
                Map<?, ?> changes = pair.get("priceChange") instanceof Map<?, ?> m ? m : Map.of();
                best = new DexCheck(
                    true, price, liq, AlphaMonitor.num(volume.get("h24")),
                    AlphaMonitor.num(changes.get("m5")), AlphaMonitor.num(changes.get("h1")),
                    AlphaMonitor.str(pair.get("dexId")), AlphaMonitor.str(pair.get("pairAddress"))
                );
            }
            return best != null ? best : new DexCheck(false, 0, 0, 0, 0, 0, "", "");
        } catch (Exception ignored) {
            return new DexCheck(false, 0, 0, 0, 0, 0, "", "");
        }
    }

    static TokenSecurity cachedSecurity(String address) {
        return SECURITY_CACHE.get(address.toLowerCase(Locale.ROOT));
    }

    static TokenSecurity inspectSecurity(String address, boolean forceRefresh) {
        String key = address.toLowerCase(Locale.ROOT);
        TokenSecurity cached = SECURITY_CACHE.get(key);
        long now = System.currentTimeMillis();
        if (!forceRefresh && cached != null && cached.verified() && now - cached.checkedAtMs() < 3_600_000L) {
            return cached;
        }
        try {
            Object response = get("https://api.gopluslabs.io/api/v1/token_security/56?contract_addresses=" + key);
            Map<?, ?> root = AlphaMonitor.map(response);
            if (!"1".equals(AlphaMonitor.str(root.get("code")))) throw new IllegalStateException("GoPlus 未返回有效结果");
            Map<?, ?> data = root.get("result") instanceof Map<?, ?> m ? m : Map.of();
            Map<?, ?> item = data.get(key) instanceof Map<?, ?> m ? m : Map.of();
            if (item.isEmpty()) {
                for (var entry : data.entrySet()) {
                    if (key.equalsIgnoreCase(String.valueOf(entry.getKey())) && entry.getValue() instanceof Map<?, ?> m) {
                        item = m;
                        break;
                    }
                }
            }
            if (item.isEmpty()) throw new IllegalStateException("未收录此合约");
            TokenSecurity parsed = parseSecurityItem(item, now);
            SECURITY_CACHE.put(key, parsed);
            return parsed;
        } catch (Exception ignored) {
            return cached != null ? cached : new TokenSecurity(
                false, false, false, false, false, false, false, false, false, false, Double.NaN, Double.NaN, now
            );
        }
    }

    private static TokenSecurity parseSecurityItem(Map<?, ?> item, long now) {
        boolean openSource = "1".equals(AlphaMonitor.str(item.get("is_open_source")));
        boolean mintable = "1".equals(AlphaMonitor.str(item.get("is_mintable")));
        boolean proxy = "1".equals(AlphaMonitor.str(item.get("is_proxy")));
        boolean honeypot = "1".equals(AlphaMonitor.str(item.get("is_honeypot")));
        boolean cannotBuy = "1".equals(AlphaMonitor.str(item.get("cannot_buy")));
        boolean cannotSellAll = "1".equals(AlphaMonitor.str(item.get("cannot_sell_all")));
        boolean pausable = "1".equals(AlphaMonitor.str(item.get("transfer_pausable")));
        boolean blacklisted = "1".equals(AlphaMonitor.str(item.get("is_blacklisted")));
        boolean slippageMod = "1".equals(AlphaMonitor.str(item.get("slippage_modifiable")));
        double buyTax = parseTaxPercent(AlphaMonitor.str(item.get("buy_tax")));
        double sellTax = parseTaxPercent(AlphaMonitor.str(item.get("sell_tax")));
        return new TokenSecurity(
            true, openSource, mintable, proxy, honeypot, cannotBuy, cannotSellAll,
            pausable, blacklisted, slippageMod, buyTax, sellTax, now
        );
    }

    private static double parseTaxPercent(String raw) {
        if (raw == null || raw.isBlank()) return Double.NaN;
        try {
            double v = Double.parseDouble(raw.trim());
            if (!Double.isFinite(v) || v < 0) return Double.NaN;
            return v <= 1.0 ? v * 100.0 : v;
        } catch (NumberFormatException e) {
            return Double.NaN;
        }
    }

    static Map<String, String> mintStatuses(List<String> addresses) {
        Map<String, String> result = new HashMap<>();
        for (String address : addresses) {
            TokenSecurity sec = inspectSecurity(address, false);
            result.put(address.toLowerCase(Locale.ROOT), sec.badge());
        }
        return result;
    }

    private static Object get(String url) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(15))
            .header("Accept", "application/json")
            .header("User-Agent", "Mozilla/5.0 AlphaBSCMonitor/4.6")
            .GET().build();
        HttpResponse<String> response = HTTP.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() != 200) throw new IllegalStateException("HTTP " + response.statusCode());
        return new AlphaMonitor.Json(response.body()).parse();
    }
}
