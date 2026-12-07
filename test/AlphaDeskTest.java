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

    public void testHourlyTweetComposerAndOAuth() throws Exception {
        // 1. Test Twitter weighted length (CJK=2, ASCII=1, URL=23)
        int w1 = TwitterPublisher.weightedLength("$RE +18%");
        check(w1 == 8, "Expected ASCII weight 8, got: " + w1);
        int w2 = TwitterPublisher.weightedLength("起爆甜区 https://x.com/abc/status/12345678901234567890");
        check(w2 == 8 + 1 + 23, "Expected CJK(8)+space(1)+URL(23)=32, got: " + w2);

        // 2. Test OAuth 1.0a RFC 5849 HMAC-SHA1 signature determinism
        TwitterPublisher.XCredentials creds = new TwitterPublisher.XCredentials(
            "xvz1evFS4wEEPTGEFPHBog",
            "kAcSOqF21Fu85e7zjz7ZN2U4ZRhfV3WpwPAoE3Z7kBw",
            "370773112-GmHxMAgYyLbNEtIKZeRNFsMKPR9EyMZeS9weJAEb",
            "LswwdoUaIvS8ltyTt5jkRh4J50vUPVVHtR2YPi5kE"
        );
        String auth = TwitterPublisher.buildOAuth1Header(
            "POST", "https://api.x.com/2/tweets", Map.of(), creds, "kYjzVBB8Y0ZFabxSWbWovY3uYSQ2pTgmZeNu2VS4cg", "1318622958"
        );
        check(auth.startsWith("OAuth ") && auth.contains("oauth_signature=\""), "Malformed OAuth header: " + auth);
        String jsonWithMedia = TwitterPublisher.buildTweetJson("Hello\n$RE", "188999000111");
        check("{\"text\":\"Hello\\n$RE\",\"media\":{\"media_ids\":[\"188999000111\"]}}".equals(jsonWithMedia),
            "Unexpected tweet JSON: " + jsonWithMedia);

        // 3. Test Calm Market Auto-Skip vs Sweet-Spot Qualification + 1200x675 Dark Card PNG
        System.setProperty("java.awt.headless", "true");
        HourlyTweetComposer composer = new HourlyTweetComposer();
        AlphaFuturesMonitor.FuturesRow calmRow = new AlphaFuturesMonitor.FuturesRow(
            "CALM", "Calm Token", "CALMUSDT", 1, "56", "BSC", "0x1111111111111111111111111111111111111111", true,
            0.50, 0.50, 0.50, 0.0, 1.2, 20_000_000, 1_500_000, 5_000_000, 1.1,
            0.01, 8, 4_000_000, 0.5, 1.0, 2.0, 20.0, 2.6, 1.02, 0.98, null,
            "震荡蓄势", "低", "NORMAL", 35, List.of(new AlphaFuturesMonitor.TagPill("期现同步", "muted")), true
        );
        HourlyTweetComposer.ComposedDraft calmDraft = composer.compose(
            List.of(calmRow), List.of(), new HourlyTweetComposer.ComposeOptions(75, 0, true)
        );
        check(!calmDraft.qualifiedForAutoPost(), "Expected calm market to skip auto-post, got qualified=true");

        AlphaFuturesMonitor.FuturesRow sweetRe = new AlphaFuturesMonitor.FuturesRow(
            "RE", "Re Protocol", "REUSDT", 1, "1", "Ethereum", "0x2222222222222222222222222222222222222222", false,
            0.2111, 0.2120, 0.2115, -0.42, 7.38, 32_000_000, 1_800_000, 89_800_000, 5.6,
            -0.238, 4, 21_500_000, 18.0, 42.0, 104.4, 67.2, 11.9, 1.68, 0.55, null,
            "价涨OI增·多头强推", "中", "SWEET", 88,
            List.of(new AlphaFuturesMonitor.TagPill("放量 5.6x", "amber"),
                new AlphaFuturesMonitor.TagPill("OI飙升 +104%", "green"),
                new AlphaFuturesMonitor.TagPill("极负费率轧空", "green")),
            true
        );
        AlphaFuturesMonitor.FuturesRow trapRiver = new AlphaFuturesMonitor.FuturesRow(
            "RIVER", "River", "RIVERUSDT", 1, "56", "BSC", "0x3333333333333333333333333333333333333333", false,
            0.8473, 0.8480, 0.8473, -0.08, 66.69, 40_700_000, 1_500_000, 173_700_000, 6.3,
            -0.008, 8, 28_000_000, -5.2, 35.0, 272.8, 68.8, 18.6, 0.85, 1.42, 42.5,
            "震荡蓄势", "高", "TRAP", 72,
            List.of(new AlphaFuturesMonitor.TagPill("追高防画门", "red")),
            true
        );

        HourlyTweetComposer.ComposedDraft hotDraft = composer.compose(
            List.of(sweetRe, trapRiver), List.of(), new HourlyTweetComposer.ComposeOptions(75, 0, true)
        );
        check(hotDraft.qualifiedForAutoPost(), "Expected sweet-spot draft to qualify for auto-post");
        check(hotDraft.weightedLength() <= 280, "Expected compact Chinese tweet <= 280 weight, got: " + hotDraft.weightedLength());
        check(hotDraft.tweetText().contains("$RE") && hotDraft.tweetText().contains("NFA"),
            "Expected $RE and NFA in tweet text: " + hotDraft.tweetText());
        check(hotDraft.cardImage().getWidth() == 1200 && hotDraft.cardImage().getHeight() == 675,
            "Unexpected card dimensions");
        byte[] png = hotDraft.cardPngBytes();
        check(png.length > 8000 && (png[0] & 0xff) == 0x89 && png[1] == 'P' && png[2] == 'N' && png[3] == 'G',
            "Invalid PNG card bytes");

        // 4. Test 4h anti-repeat cooldown when score does not advance and 1h OI is mild
        AlphaFuturesMonitor.FuturesRow mildSweetRe = new AlphaFuturesMonitor.FuturesRow(
            "RE", "Re Protocol", "REUSDT", 1, "1", "Ethereum", "0x2222222222222222222222222222222222222222", false,
            0.2111, 0.2120, 0.2115, -0.42, 7.38, 32_000_000, 1_800_000, 89_800_000, 5.6,
            -0.238, 4, 21_500_000, 3.0, 42.0, 104.4, 67.2, 11.9, 1.68, 0.55, null,
            "价涨OI增·多头强推", "中", "SWEET", 88, List.of(), true
        );
        composer.markPublished(List.of(mildSweetRe));
        HourlyTweetComposer.ComposedDraft repeatDraft = composer.compose(
            List.of(mildSweetRe), List.of(), new HourlyTweetComposer.ComposeOptions(75, 0, true)
        );
        check(!repeatDraft.qualifiedForAutoPost(), "Expected 4h cooldown to suppress duplicate unchanged tweet");
    }

    public void testCustomAlertRulesAndBarkPush() throws Exception {
        // 1. Bark key & URL normalization
        check("https://api.day.app/AbCdEf123456".equals(MobilePushNotifier.normalizeBarkPushUrl("AbCdEf123456")),
            "Bare Bark key normalization failed");
        check("https://api.day.app/AbCdEf123456".equals(MobilePushNotifier.normalizeBarkPushUrl("https://api.day.app/AbCdEf123456/test")),
            "Full Bark URL normalization failed");
        check("https://bark.example.com:8443/MyKey999".equals(MobilePushNotifier.normalizeBarkPushUrl("https://bark.example.com:8443/MyKey999/")),
            "Self-hosted Bark URL normalization failed");

        // 2. Rules persistence roundtrip
        Path tmpDir = Files.createTempDirectory("alpha-alert-rules-test");
        try {
            Path rulesFile = tmpDir.resolve("alert-rules.properties");
            MobilePushNotifier.FuturesAlertRules custom = new MobilePushNotifier.FuturesAlertRules(
                true, false, 84, 1, 2.5, 6.0, 28.0, -0.30, 90, true, 1, 1, 0,
                "https://bigbabyfxx-a11y.github.io/AlphaDesk/"
            );
            MobilePushNotifier.saveRules(rulesFile, custom);
            MobilePushNotifier.FuturesAlertRules loaded = MobilePushNotifier.loadRules(rulesFile);
            check(loaded.equals(custom), "Alert rules save/load mismatch: " + loaded);
        } finally {
            deleteRecursively(tmpDir);
        }

        // 3. Rule evaluation: score, 24h anti-chase cap, extreme funding OR, and +6 jump cooldown override
        MobilePushNotifier engine = new MobilePushNotifier();
        MobilePushNotifier.FuturesAlertRules defRules = MobilePushNotifier.FuturesAlertRules.defaults(); // minScore=80, SWEET, max24h=30, extFund=-0.25, cd=120m

        AlphaFuturesMonitor.FuturesRow sweet82 = new AlphaFuturesMonitor.FuturesRow(
            "RE", "Re Protocol", "REUSDT", 1, "1", "Ethereum", "0x2222222222222222222222222222222222222222", false,
            0.21, 0.21, 0.21, 0.0, 9.5, 30_000_000, 1_500_000, 80_000_000, 4.2,
            -0.12, 4, 20_000_000, 12.0, 30.0, 80.0, 66.0, 13.0, 1.5, 0.6, null,
            "价涨增仓", "中", "SWEET", 82, List.of(), true
        );
        long t0 = 1_700_000_000_000L;
        MobilePushNotifier.AlertDecision d1 = engine.evaluateFuturesRow(sweet82, defRules, t0);
        check(d1.shouldAlert() && d1.triggerReason().contains("82分"), "Expected first sweet82 alert, got: " + d1);

        // Immediate repeat at same score must be suppressed by cooldown
        MobilePushNotifier.AlertDecision d2 = engine.evaluateFuturesRow(sweet82, defRules, t0 + 60_000L);
        check(!d2.shouldAlert(), "Expected cooldown suppression on unchanged score");

        // Score jump >= +6 (82 -> 89) must break through cooldown
        AlphaFuturesMonitor.FuturesRow sweet89 = new AlphaFuturesMonitor.FuturesRow(
            "RE", "Re Protocol", "REUSDT", 1, "1", "Ethereum", "0x2222222222222222222222222222222222222222", false,
            0.22, 0.22, 0.22, 0.0, 12.0, 30_000_000, 1_500_000, 95_000_000, 6.0,
            -0.28, 4, 24_000_000, 20.0, 40.0, 95.0, 80.0, 16.0, 1.7, 0.5, null,
            "价涨增仓", "中", "SWEET", 89, List.of(), true
        );
        MobilePushNotifier.AlertDecision d3 = engine.evaluateFuturesRow(sweet89, defRules, t0 + 120_000L);
        check(d3.shouldAlert() && d3.triggerReason().contains("二次加速"), "Expected +6 score jump override, got: " + d3);

        // Overheated >30% 24h gain should be blocked by maxChange24hPct=30.0
        AlphaFuturesMonitor.FuturesRow chased = new AlphaFuturesMonitor.FuturesRow(
            "HOT", "Hot Token", "HOTUSDT", 1, "56", "BSC", "0x3333333333333333333333333333333333333333", false,
            1.0, 1.0, 1.0, 0.0, 45.0, 20_000_000, 1_000_000, 90_000_000, 5.0,
            -0.35, 4, 15_000_000, 10.0, 20.0, 60.0, 75.0, 15.0, 1.4, 0.7, null,
            "价涨增仓", "高", "SWEET", 85, List.of(), true
        );
        check(!engine.evaluateFuturesRow(chased, defRules, t0).shouldAlert(), "Expected maxChange24hPct ceiling to block +45% coin");

        // Extreme negative funding (<= -0.25%) in WATCH stage triggers via OR mode
        AlphaFuturesMonitor.FuturesRow squeezeWatch = new AlphaFuturesMonitor.FuturesRow(
            "SQZ", "Squeeze Token", "SQZUSDT", 1, "501", "Solana", "So111111111111111111111111111111111", false,
            0.5, 0.5, 0.5, 0.0, 4.0, 18_000_000, 900_000, 35_000_000, 1.8,
            -0.42, 4, 9_000_000, 3.0, 8.0, 15.0, 50.0, 10.0, 1.1, 0.9, null,
            "盘整蓄势", "中", "WATCH", 68, List.of(), true
        );
        MobilePushNotifier.AlertDecision dSqz = engine.evaluateFuturesRow(squeezeWatch, defRules, t0);
        check(dSqz.shouldAlert() && dSqz.triggerReason().contains("极负费率"), "Expected extreme negative funding OR trigger, got: " + dSqz);
        check("https://bigbabyfxx-a11y.github.io/AlphaDesk/?sym=SQZUSDT".equals(engine.targetJumpUrl("SQZUSDT", defRules)),
            "Unexpected mobile board jump URL");
    }

    public static void main(String[] args) throws Exception {
        AlphaDeskTest suite = new AlphaDeskTest();
        suite.testEntityLabelsAndAddressTracker();
        suite.testChipSnapshotComparison();
        suite.testAllChainFuturesMatchingAndScoring();
        suite.testPortableVaultAesRoundTrip();
        suite.testHourlyTweetComposerAndOAuth();
        suite.testCustomAlertRulesAndBarkPush();
        System.out.println("ALL AlphaDesk v5.4.0 TESTS PASSED!");
    }

    private static void deleteRecursively(Path root) {
        try (var walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (Exception ignored) {}
            });
        } catch (Exception ignored) {}
    }
}
