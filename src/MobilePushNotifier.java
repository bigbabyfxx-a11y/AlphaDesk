import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Customizable Alert Rule Engine & Apple iOS Bark APNs Push Client (v5.4.0).
 */
final class MobilePushNotifier {
    static final String DEFAULT_MOBILE_BOARD_URL = "https://bigbabyfxx-a11y.github.io/AlphaDesk/";
    static final String[] SOUNDS = {"bell", "glass", "alarm", "silence"};
    static final String[] LEVELS = {"timeSensitive", "critical", "active"};

    record FuturesAlertRules(
        boolean enabled,
        boolean combineOrExtremeFunding,
        int minScore,
        int stageMode,           // 0 = 仅起爆甜区(SWEET), 1 = 甜区+强异动, 2 = 不限阶段
        double minVolRatio7d,    // <=0 means disabled
        double minOi1hPct,       // ==0 means disabled
        double maxChange24hPct,  // <=0 means disabled
        double extremeFundingPct,// >=0 means disabled; e.g. -0.25 triggers squeeze alert
        int cooldownMinutes,
        boolean forwardOnChainAnomalies,
        int barkSoundIndex,
        int barkLevelIndex,
        int clickTargetIndex,    // 0 = AlphaDesk 手机全屏看板, 1 = 币安合约页
        String mobileBoardUrl
    ) {
        static FuturesAlertRules defaults() {
            return new FuturesAlertRules(
                true, true, 80, 0,
                0.0, 0.0, 30.0, -0.25,
                120, true, 0, 0, 0,
                DEFAULT_MOBILE_BOARD_URL
            );
        }

        String summaryBadge(boolean hasBark) {
            if (!enabled) return "提醒已关闭";
            String ch = hasBark ? "Bark手机+本机" : "仅本机弹窗(未填Bark)";
            String st = switch (stageMode) {
                case 0 -> "甜区";
                case 1 -> "甜区/强异动";
                default -> "全阶段";
            };
            return String.format(Locale.ROOT, "%s · %s≥%d分%s",
                ch, st, minScore,
                extremeFundingPct < 0 ? String.format(Locale.ROOT, " 或 费率≤%.2f%%", extremeFundingPct) : "");
        }
    }

    record AlertDecision(boolean shouldAlert, String triggerReason) {}
    private record CooldownRecord(int lastScore, long alertedAtMs) {}

    private final HttpClient http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .proxy(ProxySelector.getDefault())
        .build();
    private final Map<String, CooldownRecord> cooldowns = new ConcurrentHashMap<>();

    void clearCooldowns() {
        cooldowns.clear();
    }

    AlertDecision evaluateFuturesRow(AlphaFuturesMonitor.FuturesRow r, FuturesAlertRules rules, long nowMs) {
        if (r == null || rules == null || !rules.enabled()) {
            return new AlertDecision(false, "");
        }

        // Max 24h gain anti-chase ceiling
        if (rules.maxChange24hPct() > 0 && r.change24hPercent() > rules.maxChange24hPct()) {
            return new AlertDecision(false, "超出24h最大涨幅上限");
        }

        // Check Primary Score + Stage + Optional Vol7d/OI1h filters
        boolean stageOk = switch (rules.stageMode()) {
            case 0 -> "SWEET".equals(r.stage());
            case 1 -> "SWEET".equals(r.stage()) || "STRONG".equals(r.stage());
            default -> true;
        };
        boolean scoreOk = r.potentialScore() >= rules.minScore();
        boolean volOk = !(rules.minVolRatio7d() > 0)
            || (Double.isFinite(r.volumeRatio7d()) && r.volumeRatio7d() >= rules.minVolRatio7d());
        boolean oi1hOk = !(rules.minOi1hPct() > 0)
            || (Double.isFinite(r.oiChange1hPercent()) && r.oiChange1hPercent() >= rules.minOi1hPct());

        boolean primaryMatched = stageOk && scoreOk && volOk && oi1hOk;
        boolean extremeFundMatched = rules.extremeFundingPct() < 0
            && r.fundingRatePercent() <= rules.extremeFundingPct()
            && !"TRAP".equals(r.stage());

        boolean triggered;
        String reason;
        if (rules.combineOrExtremeFunding()) {
            triggered = primaryMatched || extremeFundMatched;
            if (primaryMatched && extremeFundMatched) reason = "起爆高分+极负费率双共振";
            else if (primaryMatched) reason = ("SWEET".equals(r.stage()) ? "起爆甜区 " : "高分异动 ") + r.potentialScore() + "分";
            else reason = String.format(Locale.ROOT, "极负费率轧空 %+.3f%%", r.fundingRatePercent());
        } else {
            triggered = primaryMatched && (rules.extremeFundingPct() >= 0 || extremeFundMatched);
            reason = "组合指标全满足 · " + r.potentialScore() + "分";
        }

        if (!triggered) {
            return new AlertDecision(false, "");
        }

        // Per-symbol cooldown with +6 score breakout override
        long cooldownMs = Math.max(1, rules.cooldownMinutes()) * 60_000L;
        CooldownRecord prev = cooldowns.get(r.perpSymbol());
        if (prev != null && (nowMs - prev.alertedAtMs() < cooldownMs)) {
            if (r.potentialScore() >= prev.lastScore() + 6) {
                reason = "二次加速跃升(" + prev.lastScore() + "->" + r.potentialScore() + "分)";
            } else {
                return new AlertDecision(false, "冷却期内");
            }
        }
        cooldowns.put(r.perpSymbol(), new CooldownRecord(r.potentialScore(), nowMs));
        return new AlertDecision(true, reason);
    }

    /**
     * Normalizes either a bare Bark key ("AbCdEf123456") or a full Bark URL ("https://api.day.app/AbCdEf123456/...")
     * into the clean POST endpoint "https://<host>/<device_key>".
     */
    static String normalizeBarkPushUrl(String rawInput) {
        if (rawInput == null) throw new IllegalArgumentException("请输入 Bark Key 或推送 URL。");
        String s = rawInput.trim();
        if (s.isEmpty()) throw new IllegalArgumentException("Bark Key 不能为空。");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c <= 0x20 || c >= 0x7f) throw new IllegalArgumentException("Bark Key / URL 只能包含英文字符与符号。");
        }
        if (s.startsWith("https://") || s.startsWith("http://")) {
            URI u = URI.create(s);
            if (u.getHost() == null) throw new IllegalArgumentException("Bark URL 缺少有效域名。");
            String path = u.getPath() == null ? "" : u.getPath();
            String[] segs = path.split("/");
            String firstSeg = "";
            for (String seg : segs) {
                if (!seg.isBlank() && !"push".equalsIgnoreCase(seg)) {
                    firstSeg = seg.trim();
                    break;
                }
            }
            if (firstSeg.length() < 6) {
                throw new IllegalArgumentException("Bark URL 中未识别到有效的设备 Key（形如 https://api.day.app/你的Key/）。");
            }
            String portPart = u.getPort() > 0 ? ":" + u.getPort() : "";
            return u.getScheme() + "://" + u.getHost() + portPart + "/" + firstSeg;
        }
        if (!s.matches("[A-Za-z0-9_-]{6,128}")) {
            throw new IllegalArgumentException("Bark Key 格式无效（应为 Bark App 首页显示的字母数字串，或完整 https://api.day.app/... 链接）。");
        }
        return "https://api.day.app/" + s;
    }

    String targetJumpUrl(String perpSymbol, FuturesAlertRules rules) {
        if (rules.clickTargetIndex() == 1) {
            return "https://www.binance.com/zh-CN/futures/" + perpSymbol;
        }
        String base = (rules.mobileBoardUrl() == null || rules.mobileBoardUrl().isBlank())
            ? DEFAULT_MOBILE_BOARD_URL : rules.mobileBoardUrl().trim();
        if (!base.endsWith("/")) base += "/";
        return (perpSymbol == null || perpSymbol.isEmpty()) ? base : (base + "?sym=" + perpSymbol);
    }

    void sendFuturesBarkAlert(
        String barkEndpoint,
        AlphaFuturesMonitor.FuturesRow r,
        String triggerReason,
        FuturesAlertRules rules
    ) throws Exception {
        String title = String.format(Locale.ROOT, "◈ %s｜$%s [%s]", triggerReason, r.alphaSymbol(), r.chainName());
        String subtitle = String.format(Locale.ROOT, "现价 $%s (%s) · 潜力分 %d",
            AlphaMonitor.futuresPriceText(r.markPrice()),
            AlphaMonitor.percentText(r.change24hPercent()),
            r.potentialScore());
        String body = String.format(Locale.ROOT,
            "费率 %+.3f%%(%dh) | 7日量比 %s | 1h OI %s / 24h OI %s | %s",
            r.fundingRatePercent(),
            r.fundingIntervalHours(),
            Double.isFinite(r.volumeRatio7d()) ? String.format(Locale.ROOT, "%.1fx", r.volumeRatio7d()) : "—",
            Double.isFinite(r.oiChange1hPercent()) ? AlphaMonitor.percentText(r.oiChange1hPercent()) : "—",
            Double.isFinite(r.oiChange24hPercent()) ? AlphaMonitor.percentText(r.oiChange24hPercent()) : "—",
            r.quadrantLabel());
        String jump = targetJumpUrl(r.perpSymbol(), rules);
        if (rules.clickTargetIndex() == 0 && jump.contains("?sym=")) {
            jump += "&alpha=" + java.net.URLEncoder.encode(r.alphaSymbol(), StandardCharsets.UTF_8)
                + "&chain=" + java.net.URLEncoder.encode(r.chainName(), StandardCharsets.UTF_8);
        }
        sendBarkRaw(barkEndpoint, title, subtitle, body, jump, rules);
    }

    void sendBarkRaw(
        String barkEndpoint,
        String title,
        String subtitle,
        String body,
        String jumpUrl,
        FuturesAlertRules rules
    ) throws Exception {
        String endpoint = normalizeBarkPushUrl(barkEndpoint);
        String sound = SOUNDS[Math.max(0, Math.min(SOUNDS.length - 1, rules.barkSoundIndex()))];
        String level = LEVELS[Math.max(0, Math.min(LEVELS.length - 1, rules.barkLevelIndex()))];

        StringBuilder json = new StringBuilder("{");
        json.append("\"title\":\"").append(esc(title)).append("\",");
        if (subtitle != null && !subtitle.isBlank()) {
            json.append("\"subtitle\":\"").append(esc(subtitle)).append("\",");
        }
        json.append("\"body\":\"").append(esc(body)).append("\",");
        json.append("\"group\":\"AlphaDesk\",");
        if (!"silence".equals(sound)) {
            json.append("\"sound\":\"").append(sound).append("\",");
        }
        json.append("\"level\":\"").append(level).append("\"");
        if ("critical".equals(level)) {
            json.append(",\"volume\":8");
        }
        if (jumpUrl != null && jumpUrl.startsWith("http")) {
            json.append(",\"url\":\"").append(esc(jumpUrl)).append("\"");
        }
        json.append('}');

        HttpRequest req = HttpRequest.newBuilder(URI.create(endpoint))
            .timeout(Duration.ofSeconds(12))
            .header("Content-Type", "application/json; charset=UTF-8")
            .header("Accept", "application/json")
            .header("User-Agent", "AlphaDesk/5.4")
            .POST(HttpRequest.BodyPublishers.ofString(json.toString(), StandardCharsets.UTF_8))
            .build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 200) {
            throw new IllegalStateException("Bark 返回 HTTP " + resp.statusCode() + "：" + resp.body());
        }
    }

    static FuturesAlertRules loadRules(Path file) {
        if (!Files.isRegularFile(file)) return FuturesAlertRules.defaults();
        Properties p = new Properties();
        try (InputStream in = Files.newInputStream(file)) {
            p.load(in);
            FuturesAlertRules d = FuturesAlertRules.defaults();
            return new FuturesAlertRules(
                Boolean.parseBoolean(p.getProperty("enabled", String.valueOf(d.enabled()))),
                Boolean.parseBoolean(p.getProperty("combineOrExtremeFunding", String.valueOf(d.combineOrExtremeFunding()))),
                parseInt(p.getProperty("minScore"), d.minScore()),
                parseInt(p.getProperty("stageMode"), d.stageMode()),
                parseDouble(p.getProperty("minVolRatio7d"), d.minVolRatio7d()),
                parseDouble(p.getProperty("minOi1hPct"), d.minOi1hPct()),
                parseDouble(p.getProperty("maxChange24hPct"), d.maxChange24hPct()),
                parseDouble(p.getProperty("extremeFundingPct"), d.extremeFundingPct()),
                parseInt(p.getProperty("cooldownMinutes"), d.cooldownMinutes()),
                Boolean.parseBoolean(p.getProperty("forwardOnChainAnomalies", String.valueOf(d.forwardOnChainAnomalies()))),
                parseInt(p.getProperty("barkSoundIndex"), d.barkSoundIndex()),
                parseInt(p.getProperty("barkLevelIndex"), d.barkLevelIndex()),
                parseInt(p.getProperty("clickTargetIndex"), d.clickTargetIndex()),
                p.getProperty("mobileBoardUrl", d.mobileBoardUrl())
            );
        } catch (Exception ignored) {
            return FuturesAlertRules.defaults();
        }
    }

    static void saveRules(Path file, FuturesAlertRules r) throws IOException {
        Files.createDirectories(file.getParent());
        Properties p = new Properties();
        p.setProperty("enabled", String.valueOf(r.enabled()));
        p.setProperty("combineOrExtremeFunding", String.valueOf(r.combineOrExtremeFunding()));
        p.setProperty("minScore", String.valueOf(r.minScore()));
        p.setProperty("stageMode", String.valueOf(r.stageMode()));
        p.setProperty("minVolRatio7d", String.valueOf(r.minVolRatio7d()));
        p.setProperty("minOi1hPct", String.valueOf(r.minOi1hPct()));
        p.setProperty("maxChange24hPct", String.valueOf(r.maxChange24hPct()));
        p.setProperty("extremeFundingPct", String.valueOf(r.extremeFundingPct()));
        p.setProperty("cooldownMinutes", String.valueOf(r.cooldownMinutes()));
        p.setProperty("forwardOnChainAnomalies", String.valueOf(r.forwardOnChainAnomalies()));
        p.setProperty("barkSoundIndex", String.valueOf(r.barkSoundIndex()));
        p.setProperty("barkLevelIndex", String.valueOf(r.barkLevelIndex()));
        p.setProperty("clickTargetIndex", String.valueOf(r.clickTargetIndex()));
        p.setProperty("mobileBoardUrl", r.mobileBoardUrl() == null ? DEFAULT_MOBILE_BOARD_URL : r.mobileBoardUrl());
        try (OutputStream out = Files.newOutputStream(file)) {
            p.store(out, "AlphaDesk Customizable Futures & Bark Push Alert Rules");
        }
    }

    private static int parseInt(String s, int def) {
        try { return s == null ? def : Integer.parseInt(s.trim()); } catch (Exception e) { return def; }
    }

    private static double parseDouble(String s, double def) {
        try { return s == null ? def : Double.parseDouble(s.trim()); } catch (Exception e) { return def; }
    }

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", "\\n")
            .replace("\r", "");
    }
}
