import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/**
 * Zero-dependency Maven Surefire POJO test suite for AlphaDesk (macOS / Windows / Linux).
 */
public class AlphaDeskTest {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAILED: " + msg);
    }

    public void testEntityLabelsAndAddressTracker() {
        String wallet = "0x1111111111111111111111111111111111111111";
        String tokenA = "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";

        String alphaLabel = PositionAnomalyMonitor.formatHolderAddress(PositionAnomalyMonitor.BINANCE_ALPHA_CUSTODY, "", Map.of());
        check(alphaLabel.contains("[币安Alpha总仓]"), "Expected Binance Alpha tag, got: " + alphaLabel);

        String v4Label = PositionAnomalyMonitor.formatHolderAddress(PositionAnomalyMonitor.PANCAKE_V4_VAULT, "", Map.of());
        check(v4Label.contains("[PancakeV4金库]"), "Expected PancakeV4 tag, got: " + v4Label);

        String mmLabel = PositionAnomalyMonitor.formatHolderAddress(PositionAnomalyMonitor.ALPHA_CROSS_MM, "", Map.of());
        check(mmLabel.contains("[Alpha跨币做市商]"), "Expected MM tag, got: " + mmLabel);

        Map<String, String> customNotes = Map.of(wallet, "测试聪明钱A");
        check("测试聪明钱A".equals(PositionAnomalyMonitor.entityTag(wallet, customNotes)), "Custom note override failed");

        List<Map<String, String>> rows = List.of(Map.of(
            "hash", "0x" + "9".repeat(64),
            "contractAddress", tokenA,
            "from", PositionAnomalyMonitor.PANCAKE_V4_VAULT,
            "to", wallet,
            "value", new BigInteger("100000000000000000000").toString(),
            "tokenDecimal", "18",
            "tokenSymbol", "FIGHT",
            "timeStamp", "1700000500",
            "nativeBnbSpent", "0.5",
            "venue", AddressTracker.KNOWN_ROUTERS.get(PositionAnomalyMonitor.PANCAKE_V4_VAULT)
        ));
        AddressTracker.Result res = AddressTracker.fromTransfers(wallet, rows);
        check(res.trades().size() == 1 && "疑似买入 · PancakeV4".equals(res.trades().get(0).kind()),
            "PancakeV4 trade label mismatch: " + res.trades());
    }

    public void testChipSnapshotComparison() throws Exception {
        String tokenA = "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        Path tmpBase = Files.createTempDirectory("alpha-chip-test");
        try (PositionAnomalyMonitor mon = new PositionAnomalyMonitor(tmpBase)) {
            Path snapDir = tmpBase.resolve("detail-data");
            Files.createDirectories(snapDir);
            String whale1 = "0x3333333333333333333333333333333333333333";
            String dev = "0x4444444444444444444444444444444444444444";
            String prevTsv = "meta\t1700000000000\t24000\t45.0\t18.5\t" + dev + "\t100000\t4.0\n"
                + "holder\t" + whale1 + "\t200000\t12.0\t0\t\n";
            Files.writeString(snapDir.resolve("chip-snap-v48-" + tokenA + ".tsv"), prevTsv, StandardCharsets.UTF_8);

            Method loadM = PositionAnomalyMonitor.class.getDeclaredMethod("loadSnapshotFromDisk", String.class);
            loadM.setAccessible(true);
            Object prevSnap = loadM.invoke(mon, tokenA);
            check(prevSnap != null, "Failed to load v4.8 chip snapshot");

            Class<?> snapClass = prevSnap.getClass();
            var ctor = snapClass.getDeclaredConstructors()[0];
            ctor.setAccessible(true);
            Map<String, PositionAnomalyMonitor.HolderEntry> curHolders = new LinkedHashMap<>();
            curHolders.put(whale1, new PositionAnomalyMonitor.HolderEntry(whale1, new BigDecimal("100000"), 6.0, false, false, "测试大户"));
            Object curSnap = ctor.newInstance(
                1700000900000L, 24100L, 48.2, 12.5, dev, new BigDecimal("40000"), 1.6, curHolders
            );

            Method cmpM = PositionAnomalyMonitor.class.getDeclaredMethod(
                "compareSnapshots", String.class, String.class, double.class, snapClass, snapClass, double.class
            );
            cmpM.setAccessible(true);
            @SuppressWarnings("unchecked")
            List<PositionAnomalyMonitor.AnomalyEvent> events = (List<PositionAnomalyMonitor.AnomalyEvent>)
                cmpM.invoke(mon, tokenA, "FIGHT", 0.02, prevSnap, curSnap, 0.5);
            check(events.size() >= 3, "Expected >=3 anomaly events, got: " + events);
        } finally {
            deleteRecursively(tmpBase);
        }
    }

    public void testAllChainFuturesMatchingAndScoring() {
        try (AlphaFuturesMonitor fut = new AlphaFuturesMonitor()) {
            check("Solana".equals(AlphaFuturesMonitor.normalizeChainName("501", "")), "Solana chain normalize failed");
            check("Ethereum".equals(AlphaFuturesMonitor.normalizeChainName("1", "")), "Ethereum chain normalize failed");
            check("BSC".equals(AlphaFuturesMonitor.normalizeChainName("56", "BNB Smart Chain")), "BSC chain normalize failed");

            Map<String, AlphaFuturesMonitor.PerpSpec> specs = Map.of(
                "REUSDT", new AlphaFuturesMonitor.PerpSpec("REUSDT", "RE"),
                "EULUSDT", new AlphaFuturesMonitor.PerpSpec("EULUSDT", "EUL"),
                "RIVERUSDT", new AlphaFuturesMonitor.PerpSpec("RIVERUSDT", "RIVER"),
                "1000BONKUSDT", new AlphaFuturesMonitor.PerpSpec("1000BONKUSDT", "1000BONK")
            );
            Map<String, AlphaFuturesMonitor.FundingRule> rules = Map.of(
                "REUSDT", new AlphaFuturesMonitor.FundingRule(4, 2.0, -2.0),
                "EULUSDT", new AlphaFuturesMonitor.FundingRule(4, 2.0, -2.0),
                "RIVERUSDT", new AlphaFuturesMonitor.FundingRule(8, 2.0, -2.0)
            );
            long now = System.currentTimeMillis();
            Map<String, AlphaFuturesMonitor.DeepMetrics> deep = Map.of(
                "REUSDT", new AlphaFuturesMonitor.DeepMetrics(5.6, 21_500_000, 18.0, 42.0, 104.4, 1.68, 0.55, now),
                "EULUSDT", new AlphaFuturesMonitor.DeepMetrics(7.1, 24_000_000, 22.0, 60.0, 147.0, 1.45, 0.62, now),
                "RIVERUSDT", new AlphaFuturesMonitor.DeepMetrics(6.3, 28_000_000, -5.2, 35.0, 272.8, 0.85, 1.42, now)
            );
            fut.configureForTest(specs, rules, deep);

            Map<String, Map<?, ?>> premMap = Map.of(
                "REUSDT", Map.of("markPrice", "0.2111", "indexPrice", "0.2120", "lastFundingRate", "-0.00238"),
                "EULUSDT", Map.of("markPrice", "1.067", "indexPrice", "1.075", "lastFundingRate", "-0.01664"),
                "RIVERUSDT", Map.of("markPrice", "0.8473", "indexPrice", "0.8480", "lastFundingRate", "-0.00008"),
                "1000BONKUSDT", Map.of("markPrice", "0.025", "indexPrice", "0.025", "lastFundingRate", "-0.0002")
            );

            AlphaFuturesMonitor.MatchCandidate m1000 = fut.matchPerpContract("BONK", "", 0.000025, premMap);
            check(m1000 != null && "1000BONKUSDT".equals(m1000.perpSymbol()) && m1000.multiplier() == 1000,
                "1000X multiplier match failed: " + m1000);

            AlphaFuturesMonitor.MatchCandidate fakeCollision = fut.matchPerpContract("RE", "", 0.00001, premMap);
            check(fakeCollision == null, "Expected collision guard to reject mismatched price token");

            AlphaFuturesMonitor.MatchCandidate mRe = fut.matchPerpContract("RE", "", 0.2115, premMap);
            AlphaFuturesMonitor.FuturesRow rowRe = fut.buildRow(
                Map.of("symbol", "RE", "name", "Re Protocol", "chainId", "1", "chainName", "Ethereum",
                    "contractAddress", "0x1234567890123456789012345678901234567890", "listingCex", false,
                    "price", "0.2115", "marketCap", "32000000", "liquidity", "1800000"),
                mRe, premMap.get("REUSDT"), Map.of("priceChangePercent", "7.38", "quoteVolume", "89800000"), null
            );
            check("SWEET".equals(rowRe.stage()), "Expected RE in SWEET stage, got: " + rowRe.stage());
            check(rowRe.potentialScore() >= 82, "Expected RE score >= 82, got: " + rowRe.potentialScore());
            check(rowRe.tags().stream().anyMatch(t -> t.text().contains("极负费率轧空")), "Missing squeeze tag on RE: " + rowRe.tags());
            check(rowRe.tags().stream().anyMatch(t -> t.text().contains("大户多·散户空")), "Missing whale L/S tag on RE: " + rowRe.tags());

            AlphaFuturesMonitor.MatchCandidate mEul = fut.matchPerpContract("EUL", "", 1.067, premMap);
            AlphaFuturesMonitor.FuturesRow rowEul = fut.buildRow(
                Map.of("symbol", "EUL", "name", "Euler Finance", "chainId", "1", "chainName", "Ethereum",
                    "contractAddress", "0xd9fcd98c322942075a5c3860693e9f4f03aae07b", "listingCex", true,
                    "price", "1.067", "marketCap", "31000000", "liquidity", "2500000"),
                mEul, premMap.get("EULUSDT"), Map.of("priceChangePercent", "20.43", "quoteVolume", "465800000"), null
            );
            check("高".equals(rowEul.adlRisk()), "Expected High ADL risk on EUL, got: " + rowEul.adlRisk());

            AlphaFuturesMonitor.MatchCandidate mRiver = fut.matchPerpContract("RIVER", "", 0.8473, premMap);
            AlphaFuturesMonitor.FuturesRow rowRiver = fut.buildRow(
                Map.of("symbol", "RIVER", "name", "River", "chainId", "56", "chainName", "BSC",
                    "contractAddress", "0xda7ad9dea9397cffddae2f8a052b82f1484252b3", "listingCex", false,
                    "price", "0.8473", "marketCap", "40700000", "liquidity", "1500000"),
                mRiver, premMap.get("RIVERUSDT"), Map.of("priceChangePercent", "66.69", "quoteVolume", "173700000"), null
            );
            check("TRAP".equals(rowRiver.stage()), "Expected RIVER in TRAP stage, got: " + rowRiver.stage());
            check(rowRiver.tags().stream().anyMatch(t -> "追高防画门".equals(t.text())), "Missing 追高防画门 tag on RIVER: " + rowRiver.tags());
            check(rowRe.potentialScore() > rowRiver.potentialScore(), "Expected SWEET RE > TRAP RIVER");
        }
    }

    public void testPortableVaultAesRoundTrip() throws Exception {
        Path tmpVault = Files.createTempDirectory("alpha-vault-test");
        String prevProp = System.getProperty("alphadesk.vault.dir");
        try {
            System.setProperty("alphadesk.vault.dir", tmpVault.toString());
            byte[] secret = "https://bsc-dataseed-public.bnbchain.org".getBytes(StandardCharsets.UTF_8);
            WalletVault.portableSaveAes("local.codex.alpha-bsc.rpc", secret);
            byte[] loaded = WalletVault.portableLoadAes("local.codex.alpha-bsc.rpc");
            check(Arrays.equals(secret, loaded), "Vault AES-GCM roundtrip mismatch");
            check(!WalletVault.storageDisplayName().isBlank(), "Expected non-blank storageDisplayName");
        } finally {
            if (prevProp == null) System.clearProperty("alphadesk.vault.dir");
            else System.setProperty("alphadesk.vault.dir", prevProp);
            deleteRecursively(tmpVault);
        }
    }

    public static void main(String[] args) throws Exception {
        AlphaDeskTest suite = new AlphaDeskTest();
        suite.testEntityLabelsAndAddressTracker();
        suite.testChipSnapshotComparison();
        suite.testAllChainFuturesMatchingAndScoring();
        suite.testPortableVaultAesRoundTrip();
        System.out.println("ALL AlphaDesk v5.1.0 TESTS PASSED!");
    }

    private static void deleteRecursively(Path root) {
        try (var walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (Exception ignored) {}
            });
        } catch (Exception ignored) {}
    }
}
