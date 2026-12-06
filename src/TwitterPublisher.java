import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.awt.*;
import java.awt.datatransfer.DataFlavor;
import java.awt.datatransfer.Transferable;
import java.awt.datatransfer.UnsupportedFlavorException;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.net.ProxySelector;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.*;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Dual-mode X (Twitter) publisher for AlphaDesk (v5.2.0):
 * 1) Full-Auto Mode: Pure-Java OAuth 1.0a (HMAC-SHA1) client for X API v2 (POST /2/tweets)
 *    + PNG media upload (upload.twitter.com/1.1/media/upload.json with graceful fallback).
 * 2) Semi-Auto Mode: Copies the 1200x675 HD Dark Quant Card image into the OS clipboard
 *    (TYPE_INT_RGB for universal macOS & Windows browser paste compatibility) and opens
 *    https://x.com/intent/tweet?text=... in the user's logged-in browser.
 */
final class TwitterPublisher {
    static final int STANDARD_MAX_WEIGHT = 280;
    private static final List<String> TWEET_API_URLS = List.of(
        "https://api.x.com/2/tweets",
        "https://api.twitter.com/2/tweets"
    );
    private static final String MEDIA_UPLOAD_V1_URL = "https://upload.twitter.com/1.1/media/upload.json";
    private static final Pattern URL_PATTERN = Pattern.compile("https?://\\S+");
    private static final String NONCE_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";

    record XCredentials(
        String apiKey,
        String apiSecret,
        String accessToken,
        String accessTokenSecret
    ) {
        boolean isComplete() {
            return validPart(apiKey) && validPart(apiSecret)
                && validPart(accessToken) && validPart(accessTokenSecret);
        }

        private static boolean validPart(String s) {
            if (s == null) return false;
            String t = s.trim();
            if (t.length() < 6 || t.length() > 512) return false;
            for (int i = 0; i < t.length(); i++) {
                char c = t.charAt(i);
                if (c <= 0x20 || c >= 0x7f) return false;
            }
            return true;
        }
    }

    record TweetResult(
        String tweetId,
        String tweetUrl,
        boolean mediaAttached,
        String note
    ) {}

    private final HttpClient http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(15))
        .proxy(ProxySelector.getDefault())
        .build();
    private final SecureRandom rng = new SecureRandom();

    /**
     * Publishes a tweet (and optional PNG card image) directly via Official X API v2.
     */
    TweetResult postTweet(String text, byte[] optionalPng, XCredentials creds) throws Exception {
        if (creds == null || !creds.isComplete()) {
            throw new IllegalArgumentException("尚未配置完整的 X 官方 API 凭据（API Key / Secret / Access Token / Secret）。");
        }
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("推文内容不能为空。");
        }

        String mediaId = null;
        String mediaNote = "";
        if (optionalPng != null && optionalPng.length > 0) {
            try {
                mediaId = uploadPngMedia(optionalPng, creds);
            } catch (Exception mediaErr) {
                mediaNote = "（配图上传受限已降级纯文本发布：" + safeMsg(mediaErr) + "）";
            }
        }

        String jsonBody = buildTweetJson(text, mediaId);
        Exception lastErr = null;
        for (String endpoint : TWEET_API_URLS) {
            try {
                String authHeader = buildOAuth1Header("POST", endpoint, Map.of(), creds, randomNonce(), epochSeconds());
                HttpRequest req = HttpRequest.newBuilder(URI.create(endpoint))
                    .timeout(Duration.ofSeconds(20))
                    .header("Authorization", authHeader)
                    .header("Content-Type", "application/json; charset=UTF-8")
                    .header("Accept", "application/json")
                    .header("User-Agent", "AlphaDesk/5.2")
                    .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8))
                    .build();

                HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                int code = resp.statusCode();
                if (code == 200 || code == 201) {
                    Map<?, ?> root = AlphaMonitor.map(new AlphaMonitor.Json(resp.body()).parse());
                    Map<?, ?> data = AlphaMonitor.map(root.get("data"));
                    String id = AlphaMonitor.str(data.get("id"));
                    if (id.isEmpty()) throw new IllegalStateException("X API 未返回推文 ID：" + truncate(resp.body(), 180));
                    String url = "https://x.com/i/web/status/" + id;
                    return new TweetResult(id, url, mediaId != null, mediaNote);
                }
                throw explainHttpError("发推接口", code, resp.body());
            } catch (IllegalStateException apiEx) {
                throw apiEx; // Definitive HTTP 4xx auth/quota error — do not retry alt domain
            } catch (Exception netEx) {
                lastErr = netEx;
            }
        }
        throw lastErr != null ? lastErr : new IllegalStateException("连接 X API 失败");
    }

    String uploadPngMedia(byte[] pngBytes, XCredentials creds) throws Exception {
        String boundary = "----AlphaDeskMedia" + randomNonce();
        ByteArrayOutputStream body = new ByteArrayOutputStream(pngBytes.length + 512);
        String partHeader = "--" + boundary + "\r\n"
            + "Content-Disposition: form-data; name=\"media\"; filename=\"alphadesk-1h.png\"\r\n"
            + "Content-Type: image/png\r\n\r\n";
        body.write(partHeader.getBytes(StandardCharsets.UTF_8));
        body.write(pngBytes);
        body.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));

        String authHeader = buildOAuth1Header("POST", MEDIA_UPLOAD_V1_URL, Map.of(), creds, randomNonce(), epochSeconds());
        HttpRequest req = HttpRequest.newBuilder(URI.create(MEDIA_UPLOAD_V1_URL))
            .timeout(Duration.ofSeconds(25))
            .header("Authorization", authHeader)
            .header("Content-Type", "multipart/form-data; boundary=" + boundary)
            .header("Accept", "application/json")
            .header("User-Agent", "AlphaDesk/5.2")
            .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray()))
            .build();

        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() == 200 || resp.statusCode() == 201 || resp.statusCode() == 202) {
            Map<?, ?> parsed = AlphaMonitor.map(new AlphaMonitor.Json(resp.body()).parse());
            String id = AlphaMonitor.str(parsed.get("media_id_string"));
            if (id.isEmpty()) id = AlphaMonitor.str(parsed.get("media_id"));
            if (!id.isEmpty()) return id;
        }
        throw explainHttpError("配图上传", resp.statusCode(), resp.body());
    }

    /**
     * Semi-Auto Mode: Copies opaque RGB card image to OS clipboard & opens X Web Intent in default browser.
     */
    static void copyImageAndOpenIntent(String text, BufferedImage cardImage) throws Exception {
        if (cardImage != null) {
            BufferedImage rgb = toOpaqueRgb(cardImage);
            Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new ImageTransferable(rgb), null);
        }
        String encoded = percentEncode(text == null ? "" : text);
        URI uri = URI.create("https://x.com/intent/tweet?text=" + encoded);
        if (!Desktop.isDesktopSupported() || !Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
            throw new IllegalStateException("当前桌面环境不支持自动唤起浏览器。");
        }
        Desktop.getDesktop().browse(uri);
    }

    static BufferedImage toOpaqueRgb(BufferedImage src) {
        if (src.getType() == BufferedImage.TYPE_INT_RGB) return src;
        BufferedImage rgb = new BufferedImage(src.getWidth(), src.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D g2 = rgb.createGraphics();
        g2.setColor(new Color(15, 19, 24));
        g2.fillRect(0, 0, src.getWidth(), src.getHeight());
        g2.drawImage(src, 0, 0, null);
        g2.dispose();
        return rgb;
    }

    /**
     * Computes X (Twitter) twitter-text v3 weighted character count:
     * - Every URL counts as 23 characters
     * - Code points U+0000..U+10FF count as 1; CJK / emoji / fullwidth symbols count as 2.
     */
    static int weightedLength(String text) {
        if (text == null || text.isEmpty()) return 0;
        String normalized = text.replace("\r\n", "\n");
        Matcher m = URL_PATTERN.matcher(normalized);
        int urlWeight = 0;
        StringBuilder stripped = new StringBuilder();
        int last = 0;
        while (m.find()) {
            stripped.append(normalized, last, m.start());
            urlWeight += 23;
            last = m.end();
        }
        stripped.append(normalized.substring(last));

        int weight = urlWeight;
        String rem = stripped.toString();
        for (int i = 0; i < rem.length(); ) {
            int cp = rem.codePointAt(i);
            i += Character.charCount(cp);
            if ((cp >= 0x0000 && cp <= 0x10FF)
                || (cp >= 0x2000 && cp <= 0x200D)
                || (cp >= 0x2010 && cp <= 0x201F)
                || (cp >= 0x2032 && cp <= 0x2037)) {
                weight += 1;
            } else {
                weight += 2;
            }
        }
        return weight;
    }

    /**
     * Truncates text cleanly on line/character boundaries to fit within maxWeight (e.g. 278).
     */
    static String fitToWeight(String text, int maxWeight) {
        if (weightedLength(text) <= maxWeight) return text;
        String normalized = text.replace("\r\n", "\n");
        StringBuilder out = new StringBuilder();
        int cur = 0;
        for (int i = 0; i < normalized.length(); ) {
            int cp = normalized.codePointAt(i);
            int charLen = Character.charCount(cp);
            int w = ((cp >= 0x0000 && cp <= 0x10FF)
                || (cp >= 0x2000 && cp <= 0x200D)
                || (cp >= 0x2010 && cp <= 0x201F)
                || (cp >= 0x2032 && cp <= 0x2037)) ? 1 : 2;
            if (cur + w > maxWeight - 2) {
                out.append("…");
                break;
            }
            out.appendCodePoint(cp);
            cur += w;
            i += charLen;
        }
        return out.toString();
    }

    /**
     * Pure-Java RFC 5849 OAuth 1.0a Authorization header builder (HMAC-SHA1).
     */
    static String buildOAuth1Header(
        String method,
        String baseUrl,
        Map<String, String> extraSignParams,
        XCredentials creds,
        String nonce,
        String timestamp
    ) throws Exception {
        Map<String, String> oauthParams = new LinkedHashMap<>();
        oauthParams.put("oauth_consumer_key", creds.apiKey().trim());
        oauthParams.put("oauth_nonce", nonce);
        oauthParams.put("oauth_signature_method", "HMAC-SHA1");
        oauthParams.put("oauth_timestamp", timestamp);
        oauthParams.put("oauth_token", creds.accessToken().trim());
        oauthParams.put("oauth_version", "1.0");

        List<String[]> allPairs = new ArrayList<>();
        for (var e : oauthParams.entrySet()) {
            allPairs.add(new String[]{percentEncode(e.getKey()), percentEncode(e.getValue())});
        }
        if (extraSignParams != null) {
            for (var e : extraSignParams.entrySet()) {
                allPairs.add(new String[]{percentEncode(e.getKey()), percentEncode(e.getValue())});
            }
        }
        allPairs.sort((a, b) -> {
            int cmp = a[0].compareTo(b[0]);
            return cmp != 0 ? cmp : a[1].compareTo(b[1]);
        });

        StringBuilder paramStr = new StringBuilder();
        for (int i = 0; i < allPairs.size(); i++) {
            if (i > 0) paramStr.append('&');
            paramStr.append(allPairs.get(i)[0]).append('=').append(allPairs.get(i)[1]);
        }

        String baseString = method.toUpperCase(Locale.ROOT) + "&"
            + percentEncode(baseUrl) + "&"
            + percentEncode(paramStr.toString());
        String signingKey = percentEncode(creds.apiSecret().trim()) + "&"
            + percentEncode(creds.accessTokenSecret().trim());

        Mac mac = Mac.getInstance("HmacSHA1");
        mac.init(new SecretKeySpec(signingKey.getBytes(StandardCharsets.US_ASCII), "HmacSHA1"));
        String signature = Base64.getEncoder().encodeToString(
            mac.doFinal(baseString.getBytes(StandardCharsets.US_ASCII))
        );
        oauthParams.put("oauth_signature", signature);

        StringBuilder header = new StringBuilder("OAuth ");
        boolean first = true;
        for (var e : oauthParams.entrySet()) {
            if (!first) header.append(", ");
            first = false;
            header.append(percentEncode(e.getKey()))
                .append("=\"")
                .append(percentEncode(e.getValue()))
                .append('"');
        }
        return header.toString();
    }

    static String percentEncode(String value) {
        if (value == null) return "";
        return URLEncoder.encode(value, StandardCharsets.UTF_8)
            .replace("+", "%20")
            .replace("*", "%2A")
            .replace("%7E", "~");
    }

    static String buildTweetJson(String text, String mediaId) {
        StringBuilder sb = new StringBuilder("{\"text\":\"");
        sb.append(escapeJson(text)).append('"');
        if (mediaId != null && !mediaId.isBlank()) {
            sb.append(",\"media\":{\"media_ids\":[\"").append(escapeJson(mediaId)).append("\"]}");
        }
        sb.append('}');
        return sb.toString();
    }

    private static String escapeJson(String s) {
        StringBuilder b = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                default -> {
                    if (c < 0x20) b.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    else b.append(c);
                }
            }
        }
        return b.toString();
    }

    private static IllegalStateException explainHttpError(String stage, int code, String body) {
        String snippet = truncate(body, 200);
        return switch (code) {
            case 401 -> new IllegalStateException(stage + "鉴权失败 (HTTP 401)：请检查 API Key / Access Token 是否填写正确，且应用已启用 OAuth 1.0a Read and Write 权限。");
            case 403 -> new IllegalStateException(stage + "被拒绝 (HTTP 403)：请在 X Developer Portal 将 App 权限改为 Read and Write 后重新生成 Access Token，或避免发送完全重复的推文。详情：" + snippet);
            case 429 -> new IllegalStateException(stage + "触发频率/月度配额限制 (HTTP 429)：请稍后重试或调大推送间隔。");
            default -> new IllegalStateException(stage + "返回 HTTP " + code + "：" + snippet);
        };
    }

    private String randomNonce() {
        char[] buf = new char[32];
        for (int i = 0; i < buf.length; i++) {
            buf[i] = NONCE_CHARS.charAt(rng.nextInt(NONCE_CHARS.length()));
        }
        return new String(buf);
    }

    private static String epochSeconds() {
        return String.valueOf(System.currentTimeMillis() / 1000L);
    }

    private static String safeMsg(Exception e) {
        return e.getMessage() == null ? e.getClass().getSimpleName() : truncate(e.getMessage(), 80);
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        String clean = s.replaceAll("\\s+", " ").trim();
        return clean.length() <= max ? clean : clean.substring(0, max) + "…";
    }

    private static final class ImageTransferable implements Transferable {
        private final Image image;
        ImageTransferable(Image image) { this.image = image; }
        @Override public DataFlavor[] getTransferDataFlavors() { return new DataFlavor[]{DataFlavor.imageFlavor}; }
        @Override public boolean isDataFlavorSupported(DataFlavor flavor) { return DataFlavor.imageFlavor.equals(flavor); }
        @Override public Object getTransferData(DataFlavor flavor) throws UnsupportedFlavorException {
            if (!isDataFlavorSupported(flavor)) throw new UnsupportedFlavorException(flavor);
            return image;
        }
    }
}
