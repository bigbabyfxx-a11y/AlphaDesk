import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.*;

final class AddressTracker {
    static final String USDT = ChainTrader.USDT.toLowerCase(Locale.ROOT);
    static final String WBNB = ChainTrader.WBNB.toLowerCase(Locale.ROOT);
    static final String USDC = "0x8ac76a51cc950d9822d68b83fe1ad97b32cd580d";
    static final String BUSD = "0xe9e7cea3dedca5984780bafc599bd69add087d56";
    static final String FDUSD = "0xc5f0f7b66764f6ec8c8dff7ba683102295e16409";
    static final String USD1 = "0x8d0d000ee44948fc98c9b98a4fa4921476f08b0d";

    static final Map<String, String> QUOTE_SYMBOLS = Map.of(
        USDT, "USDT",
        WBNB, "WBNB",
        USDC, "USDC",
        BUSD, "BUSD",
        FDUSD, "FDUSD",
        USD1, "USD1"
    );

    static final Set<String> QUOTES = QUOTE_SYMBOLS.keySet();

    static final Map<String, String> KNOWN_ROUTERS = Map.ofEntries(
        Map.entry("0x10ed43c718714eb63d5aa57b78b54704e256024e", "PancakeV2"),
        Map.entry("0x1b81d678ffb9c0263b24a97847620c99d213eb14", "PancakeV3"),
        Map.entry("0x238a358808379702088667322f80ac48bad5e6c4", "PancakeV4"),
        Map.entry("0x28e2ea090877bf75740558f6bfb36a5ffee9e9df", "UniswapV4"),
        Map.entry("0x73d8bd54f7cf5fab43fe4ef40a62d390644946db", "BinanceAlpha"),
        Map.entry("0x13f4ea83d0bd40e75c8222255bc855a974568dd4", "PancakeSmart"),
        Map.entry("0xd9c500dff816a1da21a48a732d3498bf09dc9aeb", "PancakeUniversal"),
        Map.entry("0x1a0a18ac4becddbd6389559687d1a73d8927e416", "PancakeUniversal"),
        Map.entry("0x1111111254eeb25477b68fb85ed929f73a960582", "1inchV5"),
        Map.entry("0x111111125421ca6dc452d289314280a0f8842a65", "1inchV6"),
        Map.entry("0x3b3ae790df4f312e745d270119c6052904fb6790", "OKX-DEX"),
        Map.entry("0x5c952063c7fc8610ffdb798152d69f0b9550762b", "Four.meme")
    );

    record Trade(
        long timestamp,
        String wallet,
        String kind,
        String token,
        String tokenAddress,
        BigDecimal amount,
        String quote,
        BigDecimal quoteAmount,
        String hash
    ) {}

    record Result(List<Trade> trades, boolean pageFull, String note) {
        Result(List<Trade> trades, boolean pageFull) {
            this(trades, pageFull, "");
        }
    }

    private static final class Tx {
        long timestamp;
        final Map<String, BigDecimal> net = new HashMap<>();
        final Map<String, String> symbols = new HashMap<>();
        BigDecimal nativeBnbSpent = BigDecimal.ZERO;
        BigDecimal nativeBnbReceived = BigDecimal.ZERO;
        String venue = "";
        int totalReceiptLogs = 0;
    }

    static Result fromTransfers(String wallet, List<?> transfers) {
        String owner = wallet.toLowerCase(Locale.ROOT);
        Map<String, Tx> txs = new LinkedHashMap<>();
        for (Object object : transfers) {
            if (!(object instanceof Map<?, ?> row)) continue;
            String hash = AlphaMonitor.str(row.get("hash"));
            String contract = AlphaMonitor.str(row.get("contractAddress")).toLowerCase(Locale.ROOT);
            if (!hash.matches("0x[0-9a-fA-F]{64}") || !contract.matches("0x[0-9a-f]{40}")) continue;
            int decimals;
            long timestamp;
            BigDecimal amount;
            try {
                decimals = Integer.parseInt(AlphaMonitor.str(row.get("tokenDecimal")));
                timestamp = Long.parseLong(AlphaMonitor.str(row.get("timeStamp")));
                if (decimals < 0 || decimals > 36) continue;
                amount = new BigDecimal(new BigInteger(AlphaMonitor.str(row.get("value")))).movePointLeft(decimals);
            } catch (Exception ignored) {
                continue;
            }
            String from = AlphaMonitor.str(row.get("from")).toLowerCase(Locale.ROOT);
            String to = AlphaMonitor.str(row.get("to")).toLowerCase(Locale.ROOT);
            int direction = (owner.equals(to) ? 1 : 0) - (owner.equals(from) ? 1 : 0);
            if (direction == 0) continue;

            Tx tx = txs.computeIfAbsent(hash, ignored -> new Tx());
            tx.timestamp = Math.max(tx.timestamp, timestamp);
            tx.net.merge(contract, amount.multiply(BigDecimal.valueOf(direction)), BigDecimal::add);
            tx.symbols.put(contract, AlphaMonitor.str(row.get("tokenSymbol")));

            String bnbIn = AlphaMonitor.str(row.get("nativeBnbSpent"));
            if (!bnbIn.isEmpty()) {
                try {
                    BigDecimal v = new BigDecimal(bnbIn);
                    if (v.compareTo(tx.nativeBnbSpent) > 0) tx.nativeBnbSpent = v;
                } catch (Exception ignored) {}
            }
            String bnbOut = AlphaMonitor.str(row.get("nativeBnbReceived"));
            if (!bnbOut.isEmpty()) {
                try {
                    BigDecimal v = new BigDecimal(bnbOut);
                    if (v.compareTo(tx.nativeBnbReceived) > 0) tx.nativeBnbReceived = v;
                } catch (Exception ignored) {}
            }
            String venue = AlphaMonitor.str(row.get("venue"));
            if (!venue.isEmpty() && tx.venue.isEmpty()) tx.venue = venue;
            String logCount = AlphaMonitor.str(row.get("receiptLogCount"));
            if (!logCount.isEmpty()) {
                try { tx.totalReceiptLogs = Math.max(tx.totalReceiptLogs, Integer.parseInt(logCount)); }
                catch (Exception ignored) {}
            }
        }

        List<Trade> output = new ArrayList<>();
        for (var entry : txs.entrySet()) {
            Tx tx = entry.getValue();
            String venueSuffix = tx.venue.isEmpty() ? "" : " · " + tx.venue;
            for (var leg : tx.net.entrySet()) {
                if (QUOTES.contains(leg.getKey()) || leg.getValue().signum() == 0) continue;
                boolean incoming = leg.getValue().signum() > 0;
                String quoteToken = "";
                BigDecimal quoteAmount = BigDecimal.ZERO;

                // 1) Check ERC-20 quote token moving in opposite direction
                for (var candidate : tx.net.entrySet()) {
                    if (!QUOTES.contains(candidate.getKey()) || candidate.getValue().signum() == 0) continue;
                    if (candidate.getValue().signum() == leg.getValue().signum()) continue;
                    if (candidate.getValue().abs().compareTo(quoteAmount) > 0) {
                        quoteToken = QUOTE_SYMBOLS.getOrDefault(candidate.getKey(),
                            tx.symbols.getOrDefault(candidate.getKey(), "支付资产"));
                        quoteAmount = candidate.getValue().abs();
                    }
                }

                // 2) Check Native BNB leg (tx.value / WBNB Deposit on buy, WBNB Withdrawal on sell)
                if (quoteToken.isEmpty()) {
                    if (incoming && tx.nativeBnbSpent.signum() > 0) {
                        quoteToken = "BNB";
                        quoteAmount = tx.nativeBnbSpent;
                    } else if (!incoming && tx.nativeBnbReceived.signum() > 0) {
                        quoteToken = "BNB";
                        quoteAmount = tx.nativeBnbReceived;
                    }
                }

                String kind;
                if (!quoteToken.isEmpty()) {
                    kind = (incoming ? "疑似买入" : "疑似卖出") + venueSuffix;
                } else if (tx.totalReceiptLogs >= 3 && !tx.venue.isEmpty()) {
                    kind = (incoming ? "疑似买入" : "疑似卖出") + venueSuffix;
                } else {
                    kind = incoming ? "转入·未确认成交" : "转出·未确认成交";
                }

                output.add(new Trade(
                    tx.timestamp,
                    owner,
                    kind,
                    tx.symbols.getOrDefault(leg.getKey(), "代币"),
                    leg.getKey(),
                    leg.getValue().abs(),
                    quoteToken,
                    quoteAmount,
                    entry.getKey()
                ));
            }
        }
        output.sort(Comparator.comparingLong(Trade::timestamp).reversed());
        return new Result(output, transfers.size() >= 300);
    }
}
