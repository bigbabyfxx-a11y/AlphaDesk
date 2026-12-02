import org.web3j.abi.FunctionReturnDecoder;
import org.web3j.abi.TypeReference;
import org.web3j.abi.datatypes.Utf8String;
import org.web3j.protocol.Web3j;
import org.web3j.protocol.Web3jService;
import org.web3j.protocol.core.DefaultBlockParameterName;
import org.web3j.protocol.core.DefaultBlockParameterNumber;
import org.web3j.protocol.core.Request;
import org.web3j.protocol.core.methods.request.Transaction;
import org.web3j.protocol.core.methods.response.*;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/**
 * Batch ERC-20 & Native BNB DEX swap scanner for tracked BSC addresses.
 * Combines multiple addresses into shared topic-OR log queries or shared block-receipt scans,
 * caches block timestamps & token metadata on disk, and inspects receipt/tx context for native BNB legs.
 */
final class RpcAddressTracker implements AutoCloseable {
    static final String TRANSFER = "0xddf252ad1be2c89b69c2b068fc378daa952ba7f163c4a11628f55a4df523b3ef";
    static final String WBNB_DEPOSIT = "0xe1fffcc4923d04b559f4d29a8bfc6cda04eb5b0d3c460751c2402c5c5cc9109c";
    static final String WBNB_WITHDRAWAL = "0x7fcf532c15f0a6db0bd6d0e038bea71d30d808c7d98cb3bf7268a95bf5081b65";
    static final String V2_SWAP = "0xd78ad95fa46c994b6551d0da85fc275fe613ce37657fb8d5e3d130840159d82";
    static final String V3_SWAP = "0xc42079f94a6350d7e6235f29174924f928cc2ac818eb64fed8004e115fbcca67";

    private static final Path META_CACHE_FILE = Paths.get(
        System.getProperty("user.home"), "Documents", "BinanceAlphaBSC", "detail-data", "token-meta-cache.tsv"
    );

    record TxExtra(
        String from,
        String to,
        BigDecimal nativeValueBnb,
        BigDecimal wbnbDeposit,
        BigDecimal wbnbWithdrawal,
        String venue,
        int logCount
    ) {}

    private final Map<String, BigInteger> cursors = new HashMap<>();
    private final Map<String, List<Map<String, String>>> history = new HashMap<>();
    private final Map<String, String[]> metadata = new HashMap<>();
    private final Map<BigInteger, Long> blockTimes = new LinkedHashMap<>(256, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<BigInteger, Long> eldest) { return size() > 512; }
    };
    private final Map<BigInteger, List<Log>> receiptCache = new LinkedHashMap<>(192, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<BigInteger, List<Log>> eldest) { return size() > 180; }
    };
    private final Map<String, List<Log>> txLogsFromReceipts = new LinkedHashMap<>(512, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, List<Log>> eldest) { return size() > 800; }
    };
    private final Map<String, TxExtra> txExtraCache = new LinkedHashMap<>(256, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, TxExtra> eldest) { return size() > 500; }
    };

    private int sharedChunkSize = 16;
    private boolean receiptFallback;
    private boolean arrayTopicUnsupported;
    private String activeEndpoint = "";
    private Web3jService service;
    private Web3j web3;

    RpcAddressTracker() {
        seedKnownTokens();
        loadMetaCache();
    }

    private void seedKnownTokens() {
        metadata.put(AddressTracker.USDT, new String[]{"18", "USDT"});
        metadata.put(AddressTracker.WBNB, new String[]{"18", "WBNB"});
        metadata.put(AddressTracker.USDC, new String[]{"18", "USDC"});
        metadata.put(AddressTracker.BUSD, new String[]{"18", "BUSD"});
        metadata.put(AddressTracker.FDUSD, new String[]{"18", "FDUSD"});
        metadata.put(AddressTracker.USD1, new String[]{"18", "USD1"});
    }

    private void loadMetaCache() {
        try {
            if (!Files.exists(META_CACHE_FILE)) return;
            for (String line : Files.readAllLines(META_CACHE_FILE, StandardCharsets.UTF_8)) {
                String[] parts = line.split("\t", 3);
                if (parts.length == 3 && parts[0].matches("0x[0-9a-f]{40}")) {
                    metadata.putIfAbsent(parts[0], new String[]{parts[1], parts[2]});
                }
            }
        } catch (Exception ignored) {}
    }

    private void persistMetaEntry(String contract, String[] info) {
        try {
            Files.createDirectories(META_CACHE_FILE.getParent());
            String line = contract + "\t" + info[0] + "\t" + info[1].replace("\t", " ") + "\n";
            Files.writeString(META_CACHE_FILE, line, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception ignored) {}
    }

    synchronized void ensureOpen(String endpoint) throws Exception {
        if (web3 != null && endpoint.equals(activeEndpoint)) {
            try {
                var ping = web3.ethChainId().send();
                if (!ping.hasError() && BigInteger.valueOf(56).equals(ping.getChainId())) return;
            } catch (Exception ignored) {
                close();
            }
        }
        if (!endpoint.equals(activeEndpoint)) {
            receiptFallback = false;
            arrayTopicUnsupported = false;
            sharedChunkSize = 16;
            receiptCache.clear();
            txLogsFromReceipts.clear();
            activeEndpoint = endpoint;
        }
        close();
        service = ChainTrader.connect(endpoint);
        web3 = Web3j.build(service);
        try {
            var chain = web3.ethChainId().send();
            if (chain.hasError() || !BigInteger.valueOf(56).equals(chain.getChainId()))
                throw new IllegalStateException("RPC 必须是 BSC 主网（chainId 56）。");
        } catch (Exception ex) {
            close();
            throw ex;
        }
    }

    synchronized Map<String, AddressTracker.Result> fetchAll(Collection<String> rawWallets) throws Exception {
        if (web3 == null) throw new IllegalStateException("RPC 尚未连接。");
        List<String> wallets = new ArrayList<>();
        for (String w : rawWallets) {
            String owner = w.toLowerCase(Locale.ROOT);
            if (owner.matches("0x[0-9a-f]{40}")) wallets.add(owner);
        }
        if (wallets.isEmpty()) return Map.of();

        var heightResult = web3.ethBlockNumber().send();
        if (heightResult.hasError()) throw new IllegalStateException(heightResult.getError().getMessage());
        BigInteger latest = heightResult.getBlockNumber().subtract(BigInteger.valueOf(3));
        if (latest.signum() < 0) {
            Map<String, AddressTracker.Result> empty = new LinkedHashMap<>();
            for (String w : wallets) empty.put(w, new AddressTracker.Result(List.of(), false));
            return empty;
        }

        // Group wallets by start block so synced wallets share a single RPC scan pass
        Map<BigInteger, List<String>> groups = new LinkedHashMap<>();
        Map<String, Boolean> gapped = new HashMap<>();
        for (String owner : wallets) {
            BigInteger cursor = cursors.get(owner);
            BigInteger start = cursor == null
                ? latest.subtract(BigInteger.valueOf(39)).max(BigInteger.ZERO)
                : cursor.add(BigInteger.ONE);
            boolean gap = latest.subtract(start).compareTo(BigInteger.valueOf(319)) > 0;
            if (gap) start = latest.subtract(BigInteger.valueOf(319));
            gapped.put(owner, gap);
            groups.computeIfAbsent(start, k -> new ArrayList<>()).add(owner);
        }

        Map<String, AddressTracker.Result> results = new LinkedHashMap<>();
        for (var groupEntry : groups.entrySet()) {
            BigInteger start = groupEntry.getKey();
            List<String> groupWallets = groupEntry.getValue();
            if (start.compareTo(latest) > 0) {
                for (String owner : groupWallets) {
                    AddressTracker.Result parsed = AddressTracker.fromTransfers(owner, history.getOrDefault(owner, List.of()));
                    results.put(owner, new AddressTracker.Result(parsed.trades(), gapped.getOrDefault(owner, false)));
                }
                continue;
            }
            scanGroup(start, latest, groupWallets, gapped, results);
        }
        return results;
    }

    private void scanGroup(BigInteger start, BigInteger latest, List<String> groupWallets,
                           Map<String, Boolean> gapped, Map<String, AddressTracker.Result> outResults) throws Exception {
        Map<String, String> topicToWallet = new LinkedHashMap<>();
        List<String> topicsList = new ArrayList<>();
        for (String owner : groupWallets) {
            String t = "0x" + "0".repeat(24) + owner.substring(2);
            topicToWallet.put(t.toLowerCase(Locale.ROOT), owner);
            topicsList.add(t);
        }

        LinkedHashMap<String, Log> logs = new LinkedHashMap<>();
        BigInteger block = start;
        BigInteger scannedTo = start.subtract(BigInteger.ONE);
        String partialError = "";
        int chunk = Math.min(sharedChunkSize, 32);

        while (block.compareTo(latest) <= 0) {
            BigInteger end = block.add(BigInteger.valueOf(chunk - 1L)).min(latest);
            try {
                LinkedHashMap<String, Log> batch = new LinkedHashMap<>();
                for (boolean incoming : new boolean[]{true, false}) {
                    for (Log log : queryLogsBatch(block, end, topicsList, incoming)) {
                        batch.put(log.getTransactionHash() + ":" + log.getLogIndex(), log);
                    }
                }
                logs.putAll(batch);
                scannedTo = end;
                block = end.add(BigInteger.ONE);
            } catch (RangeLimitException ex) {
                if (ex.rateLimited) {
                    try { Thread.sleep(450); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                }
                if (chunk == 1) {
                    receiptFallback = true;
                    chunk = 4;
                    continue;
                }
                chunk = Math.max(1, chunk / 2);
                sharedChunkSize = chunk;
            } catch (Exception ex) {
                if (scannedTo.compareTo(start) < 0) throw ex;
                partialError = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
                break;
            }
        }
        sharedChunkSize = chunk;

        // Partition matched logs by tracked wallet & txHash so we can detect missing ERC-20 quote legs
        Map<String, List<Log>> logsByWallet = new HashMap<>();
        Map<String, Set<String>> walletTxContracts = new HashMap<>();
        for (Log log : logs.values()) {
            if (log.getTopics() == null || log.getTopics().size() < 3 || log.getData() == null || !log.getData().matches("0x[0-9a-fA-F]{64}"))
                continue;
            String fromTopic = log.getTopics().get(1).toLowerCase(Locale.ROOT);
            String toTopic = log.getTopics().get(2).toLowerCase(Locale.ROOT);
            String contract = log.getAddress().toLowerCase(Locale.ROOT);
            for (String candidateTopic : List.of(fromTopic, toTopic)) {
                String matchedOwner = topicToWallet.get(candidateTopic);
                if (matchedOwner != null) {
                    logsByWallet.computeIfAbsent(matchedOwner, k -> new ArrayList<>()).add(log);
                    walletTxContracts.computeIfAbsent(matchedOwner + ":" + log.getTransactionHash(), k -> new HashSet<>()).add(contract);
                }
            }
        }

        for (String owner : groupWallets) {
            List<Log> ownerLogs = logsByWallet.getOrDefault(owner, List.of());
            List<Map<String, String>> additions = new ArrayList<>();
            Set<String> seenLogKeys = new HashSet<>();

            for (Log log : ownerLogs) {
                String logKey = log.getTransactionHash() + ":" + log.getLogIndex();
                if (!seenLogKeys.add(logKey)) continue;
                String contract = log.getAddress().toLowerCase(Locale.ROOT);
                String[] token = metadata.get(contract);
                if (token == null) {
                    token = readToken(contract);
                    if (token != null) {
                        metadata.put(contract, token);
                        persistMetaEntry(contract, token);
                    }
                }
                if (token == null) continue;

                long time = readBlockTimestamp(log.getBlockNumber());
                String txHash = log.getTransactionHash();
                Map<String, String> row = new HashMap<>();
                row.put("hash", txHash);
                row.put("contractAddress", contract);
                row.put("from", "0x" + log.getTopics().get(1).substring(26));
                row.put("to", "0x" + log.getTopics().get(2).substring(26));
                row.put("value", new BigInteger(log.getData().substring(2), 16).toString());
                row.put("tokenDecimal", token[0]);
                row.put("tokenSymbol", token[1]);
                row.put("timeStamp", Long.toString(time));

                // Inspect native BNB / DEX router context if this tx has no direct ERC-20 quote token for this wallet
                Set<String> contractsInTx = walletTxContracts.getOrDefault(owner + ":" + txHash, Set.of());
                boolean hasErc20QuoteLeg = false;
                for (String c : contractsInTx) {
                    if (AddressTracker.QUOTES.contains(c)) {
                        hasErc20QuoteLeg = true;
                        break;
                    }
                }
                TxExtra extra = hasErc20QuoteLeg ? txExtraCache.get(txHash) : inspectTxExtra(txHash);
                if (extra != null) {
                    BigDecimal bnbSpent = BigDecimal.ZERO;
                    if (owner.equalsIgnoreCase(extra.from()) && extra.nativeValueBnb().signum() > 0) {
                        bnbSpent = extra.nativeValueBnb();
                    } else if (extra.wbnbDeposit().signum() > 0) {
                        bnbSpent = extra.wbnbDeposit();
                    }
                    if (bnbSpent.signum() > 0) row.put("nativeBnbSpent", bnbSpent.toPlainString());
                    if (extra.wbnbWithdrawal().signum() > 0) row.put("nativeBnbReceived", extra.wbnbWithdrawal().toPlainString());
                    if (!extra.venue().isEmpty()) row.put("venue", extra.venue());
                    row.put("receiptLogCount", Integer.toString(extra.logCount()));
                }
                additions.add(row);
            }

            List<Map<String, String>> saved = history.computeIfAbsent(owner, ignored -> new ArrayList<>());
            saved.addAll(additions);
            if (saved.size() > 1200) saved.subList(0, saved.size() - 1200).clear();
            if (scannedTo.compareTo(start) >= 0) {
                cursors.put(owner, scannedTo);
            }
            AddressTracker.Result parsed = AddressTracker.fromTransfers(owner, saved);
            outResults.put(owner, new AddressTracker.Result(parsed.trades(), gapped.getOrDefault(owner, false), partialError));
        }
    }

    private long readBlockTimestamp(BigInteger number) {
        Long cached = blockTimes.get(number);
        if (cached != null) return cached;
        try {
            var result = web3.ethGetBlockByNumber(new DefaultBlockParameterNumber(number), false).send();
            if (result.hasError() || result.getBlock() == null) throw new IllegalStateException("无法读取区块时间。");
            long ts = result.getBlock().getTimestamp().longValueExact();
            blockTimes.put(number, ts);
            return ts;
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private TxExtra inspectTxExtra(String txHash) {
        TxExtra cached = txExtraCache.get(txHash);
        if (cached != null) return cached;
        try {
            List<Log> txLogs = txLogsFromReceipts.get(txHash);
            String txFrom = "";
            String txTo = "";
            BigDecimal nativeValue = BigDecimal.ZERO;

            var txResp = web3.ethGetTransactionByHash(txHash).send();
            if (!txResp.hasError() && txResp.getTransaction().isPresent()) {
                var txObj = txResp.getTransaction().get();
                txFrom = txObj.getFrom() == null ? "" : txObj.getFrom().toLowerCase(Locale.ROOT);
                txTo = txObj.getTo() == null ? "" : txObj.getTo().toLowerCase(Locale.ROOT);
                if (txObj.getValue() != null && txObj.getValue().signum() > 0) {
                    nativeValue = new BigDecimal(txObj.getValue()).movePointLeft(18);
                }
            }

            if (txLogs == null) {
                var receiptResp = web3.ethGetTransactionReceipt(txHash).send();
                if (!receiptResp.hasError() && receiptResp.getTransactionReceipt().isPresent()) {
                    TransactionReceipt r = receiptResp.getTransactionReceipt().get();
                    if (txTo.isEmpty() && r.getTo() != null) txTo = r.getTo().toLowerCase(Locale.ROOT);
                    if (txFrom.isEmpty() && r.getFrom() != null) txFrom = r.getFrom().toLowerCase(Locale.ROOT);
                    txLogs = r.getLogs() != null ? r.getLogs() : List.of();
                } else {
                    txLogs = List.of();
                }
            }

            BigInteger depositWei = BigInteger.ZERO;
            BigInteger withdrawalWei = BigInteger.ZERO;
            String venue = AddressTracker.KNOWN_ROUTERS.getOrDefault(txTo, "");
            boolean sawV2Swap = false;
            boolean sawV3Swap = false;

            for (Log l : txLogs) {
                if (l.isRemoved() || l.getTopics() == null || l.getTopics().isEmpty()) continue;
                String t0 = l.getTopics().get(0).toLowerCase(Locale.ROOT);
                String emitter = l.getAddress() == null ? "" : l.getAddress().toLowerCase(Locale.ROOT);
                if (AddressTracker.WBNB.equals(emitter)) {
                    String data = l.getData();
                    if (WBNB_DEPOSIT.equals(t0) && data != null && data.matches("0x[0-9a-fA-F]{64}")) {
                        depositWei = depositWei.add(new BigInteger(data.substring(2), 16));
                    } else if (WBNB_WITHDRAWAL.equals(t0) && data != null && data.matches("0x[0-9a-fA-F]{64}")) {
                        withdrawalWei = withdrawalWei.add(new BigInteger(data.substring(2), 16));
                    }
                } else if (V2_SWAP.equals(t0)) {
                    sawV2Swap = true;
                } else if (V3_SWAP.equals(t0)) {
                    sawV3Swap = true;
                }
                if (venue.isEmpty() && AddressTracker.KNOWN_ROUTERS.containsKey(emitter)) {
                    venue = AddressTracker.KNOWN_ROUTERS.get(emitter);
                }
            }
            if (venue.isEmpty()) {
                if (sawV3Swap && sawV2Swap) venue = "DEX聚合";
                else if (sawV3Swap) venue = "DEX-V3";
                else if (sawV2Swap) venue = "DEX-V2";
            }

            TxExtra extra = new TxExtra(
                txFrom,
                txTo,
                nativeValue,
                new BigDecimal(depositWei).movePointLeft(18),
                new BigDecimal(withdrawalWei).movePointLeft(18),
                venue,
                txLogs.size()
            );
            txExtraCache.put(txHash, extra);
            return extra;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static final class RangeLimitException extends Exception {
        final boolean rateLimited;
        RangeLimitException(String message, boolean rateLimited) {
            super(message);
            this.rateLimited = rateLimited;
        }
    }

    private List<Log> queryLogsBatch(BigInteger from, BigInteger to, List<String> walletTopics, boolean incoming) throws Exception {
        if (receiptFallback) return queryReceiptsBatch(from, to, walletTopics, incoming);
        if (walletTopics.size() > 1 && arrayTopicUnsupported) {
            List<Log> combined = new ArrayList<>();
            for (String single : walletTopics) combined.addAll(queryLogsSingleOrArray(from, to, single, incoming));
            return combined;
        }
        Object topicParam = walletTopics.size() == 1 ? walletTopics.get(0) : walletTopics;
        try {
            return queryLogsSingleOrArray(from, to, topicParam, incoming);
        } catch (IllegalArgumentException topicEx) {
            if (walletTopics.size() > 1) {
                arrayTopicUnsupported = true;
                List<Log> combined = new ArrayList<>();
                for (String single : walletTopics) combined.addAll(queryLogsSingleOrArray(from, to, single, incoming));
                return combined;
            }
            throw topicEx;
        }
    }

    private List<Log> queryLogsSingleOrArray(BigInteger from, BigInteger to, Object topicParam, boolean incoming) throws Exception {
        List<Object> topics = new ArrayList<>();
        topics.add(TRANSFER);
        if (incoming) {
            topics.add(null);
            topics.add(topicParam);
        } else {
            topics.add(topicParam);
        }
        Map<String, Object> filter = Map.of(
            "fromBlock", "0x" + from.toString(16),
            "toBlock", "0x" + to.toString(16),
            "topics", topics
        );
        EthLog response = new Request<>("eth_getLogs", List.of(filter), service, EthLog.class).send();
        if (response.hasError()) {
            String message = response.getError().getMessage();
            String lower = message == null ? "" : message.toLowerCase(Locale.ROOT);
            boolean rateLim = lower.contains("429") || lower.contains("rate limit") || lower.contains("too many requests") || lower.contains("compute units");
            if (rateLim || lower.contains("limit exceeded") || lower.contains("too many results") || lower.contains("more than")
                || lower.contains("block range") || lower.contains("range too large") || lower.contains("query limit")
                || lower.contains("max_block") || lower.contains("exceed")) {
                throw new RangeLimitException(message, rateLim);
            }
            if (lower.contains("invalid argument") || lower.contains("topic")) {
                throw new IllegalArgumentException(message);
            }
            throw new IllegalStateException("eth_getLogs 查询失败：" + message);
        }
        List<Log> output = new ArrayList<>();
        for (EthLog.LogResult<?> item : response.getLogs()) {
            if (!(item.get() instanceof Log log) || log.isRemoved()) continue;
            output.add(log);
        }
        return output;
    }

    private List<Log> queryReceiptsBatch(BigInteger from, BigInteger to, List<String> walletTopics, boolean incoming) throws Exception {
        Set<String> targetSet = new HashSet<>();
        for (String t : walletTopics) targetSet.add(t.toLowerCase(Locale.ROOT));
        List<Log> matches = new ArrayList<>();

        for (BigInteger block = from; block.compareTo(to) <= 0; block = block.add(BigInteger.ONE)) {
            List<Log> all = receiptCache.get(block);
            if (all == null) {
                EthGetBlockReceipts response = new Request<>("eth_getBlockReceipts", List.of("0x" + block.toString(16)), service, EthGetBlockReceipts.class).send();
                if (response.hasError()) {
                    String msg = response.getError().getMessage();
                    String lower = msg == null ? "" : msg.toLowerCase(Locale.ROOT);
                    if (lower.contains("429") || lower.contains("rate limit") || lower.contains("too many requests")) {
                        Thread.sleep(500);
                        response = new Request<>("eth_getBlockReceipts", List.of("0x" + block.toString(16)), service, EthGetBlockReceipts.class).send();
                    }
                    if (response.hasError()) {
                        throw new IllegalStateException("节点的区块收据查询失败：" + response.getError().getMessage());
                    }
                }
                List<Log> loaded = new ArrayList<>();
                for (var receipt : response.getBlockReceipts().orElseThrow(() -> new IllegalStateException("节点未返回区块收据。"))) {
                    if (receipt.getLogs() != null) {
                        loaded.addAll(receipt.getLogs());
                        if (receipt.getTransactionHash() != null) {
                            txLogsFromReceipts.put(receipt.getTransactionHash(), receipt.getLogs());
                        }
                    }
                }
                receiptCache.put(block, loaded);
                all = loaded;
            }
            for (Log log : all) {
                if (log.isRemoved() || log.getTopics() == null || log.getTopics().size() < 3) continue;
                if (!TRANSFER.equalsIgnoreCase(log.getTopics().get(0))) continue;
                String account = log.getTopics().get(incoming ? 2 : 1).toLowerCase(Locale.ROOT);
                if (targetSet.contains(account)) matches.add(log);
            }
        }
        return matches;
    }

    boolean usingReceiptFallback() {
        return receiptFallback;
    }

    private String[] readToken(String contract) {
        try {
            EthCall decimals = web3.ethCall(Transaction.createEthCallTransaction(null, contract, "0x313ce567"), DefaultBlockParameterName.LATEST).send();
            if (decimals.hasError() || decimals.getValue() == null || decimals.getValue().length() < 66) return null;
            int digits = new BigInteger(decimals.getValue().substring(2), 16).intValueExact();
            if (digits < 0 || digits > 36) return null;
            String symbol = contract.substring(0, 6) + "…";
            EthCall name = web3.ethCall(Transaction.createEthCallTransaction(null, contract, "0x95d89b41"), DefaultBlockParameterName.LATEST).send();
            if (!name.hasError() && name.getValue() != null && name.getValue().length() >= 66) {
                try {
                    @SuppressWarnings({"rawtypes", "unchecked"})
                    var values = FunctionReturnDecoder.decode(name.getValue(), (List) List.of(new TypeReference<Utf8String>() {}));
                    if (!values.isEmpty()) symbol = String.valueOf(((org.web3j.abi.datatypes.Type<?>) values.get(0)).getValue());
                } catch (Exception ignored) {
                    byte[] bytes = new byte[32];
                    String hex = name.getValue().substring(2, 66);
                    for (int i = 0; i < 32; i++) bytes[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
                    symbol = new String(bytes, StandardCharsets.UTF_8).replace("\0", "").trim();
                }
            }
            if (symbol.isBlank()) symbol = contract.substring(0, 6) + "…";
            return new String[]{Integer.toString(digits), symbol.length() > 32 ? symbol.substring(0, 32) : symbol};
        } catch (Exception ex) {
            return null;
        }
    }

    synchronized void remove(String wallet) {
        String key = wallet.toLowerCase(Locale.ROOT);
        cursors.remove(key);
        history.remove(key);
    }

    @Override
    public synchronized void close() {
        if (web3 != null) {
            web3.shutdown();
            web3 = null;
        }
        if (service != null) {
            try { service.close(); } catch (Exception ignored) {}
            service = null;
        }
    }
}
