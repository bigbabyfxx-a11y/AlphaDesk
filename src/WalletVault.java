import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermission;
import java.security.CodeSource;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * Cross-platform local secret storage for BSC wallet private key, RPC URL, and Etherscan API key:
 * - macOS   : Native macOS Keychain via alpha-keychain-helper (stdin/stdout, zero argv exposure)
 * - Windows : Native Windows DPAPI (ProtectedData CurrentUser scope via hidden PowerShell stdin/stdout)
 * - Other   : Local user-only AES-256-GCM encrypted vault (~/.alphadesk/vault)
 */
final class WalletVault {
    static final Path LEGACY_FILE = Paths.get(System.getProperty("user.home"), "Documents", "BinanceAlphaBSC", "wallet.vault");
    private static final String WALLET_SERVICE = "local.codex.alpha-bsc.wallet";
    private static final String RPC_SERVICE = "local.codex.alpha-bsc.rpc";
    private static final String API_SERVICE = "local.codex.alpha-bsc.etherscan";
    private static final String X_AUTH_SERVICE = "local.codex.alpha-bsc.xauth";
    private static final String BARK_SERVICE = "local.codex.alpha-bsc.bark";

    private static final String OS_NAME = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
    private static final boolean IS_MAC = OS_NAME.contains("mac") || OS_NAME.contains("darwin");
    private static final boolean IS_WIN = OS_NAME.contains("win");

    static boolean isMac() { return IS_MAC; }
    static boolean isWindows() { return IS_WIN; }

    static String storageDisplayName() {
        if (IS_MAC) return "macOS 钥匙串";
        if (IS_WIN) return "Windows DPAPI 系统加密凭据库";
        return "本机 AES-256 加密保险箱";
    }

    static void save(char[] privateKey) throws Exception {
        char[] normalized = privateKey;
        if (privateKey.length == 66 && privateKey[0] == '0' && (privateKey[1] == 'x' || privateKey[1] == 'X'))
            normalized = Arrays.copyOfRange(privateKey, 2, 66);
        try {
            if (normalized.length != 64) throw new IllegalArgumentException("私钥必须是 64 位十六进制字符。");
            for (char c : normalized) {
                if (Character.digit(c, 16) < 0) throw new IllegalArgumentException("私钥必须是 64 位十六进制字符。");
            }
            writeSecret(WALLET_SERVICE, normalized);
        } finally {
            if (normalized != privateKey) Arrays.fill(normalized, '\0');
        }
    }

    static char[] unlock() throws Exception {
        byte[] data = readSecret(WALLET_SERVICE);
        try {
            if (data.length != 64) throw new IllegalStateException(storageDisplayName() + "中的私钥格式不正确。");
            char[] key = new char[64];
            for (int i = 0; i < 64; i++) key[i] = (char) (data[i] & 0xff);
            return key;
        } finally {
            Arrays.fill(data, (byte) 0);
        }
    }

    static void saveRpc(String endpoint) throws Exception {
        if (endpoint == null) throw new IllegalArgumentException("RPC 节点地址不能为空。");
        String trimmed = endpoint.trim();
        if (!(trimmed.startsWith("wss://") || trimmed.startsWith("https://")) || trimmed.length() > 4096)
            throw new IllegalArgumentException("RPC 节点地址格式无效。");
        char[] secret = trimmed.toCharArray();
        try {
            writeSecret(RPC_SERVICE, secret);
        } finally {
            Arrays.fill(secret, '\0');
        }
    }

    static String loadRpc() throws Exception {
        byte[] data = readSecret(RPC_SERVICE);
        try {
            return new String(data, StandardCharsets.UTF_8);
        } finally {
            Arrays.fill(data, (byte) 0);
        }
    }

    static void saveApiKey(String key) throws Exception {
        if (key == null || !key.matches("[A-Za-z0-9_-]{8,256}"))
            throw new IllegalArgumentException("Etherscan API Key 格式无效。");
        char[] secret = key.toCharArray();
        try {
            writeSecret(API_SERVICE, secret);
        } finally {
            Arrays.fill(secret, '\0');
        }
    }

    static String loadApiKey() throws Exception {
        byte[] data = readSecret(API_SERVICE);
        try {
            return new String(data, StandardCharsets.US_ASCII);
        } finally {
            Arrays.fill(data, (byte) 0);
        }
    }

    static boolean hasWallet() throws Exception { return exists(WALLET_SERVICE); }
    static boolean hasRpc() throws Exception { return exists(RPC_SERVICE); }
    static boolean hasApiKey() throws Exception { return exists(API_SERVICE); }
    static boolean hasXCredentials() throws Exception { return exists(X_AUTH_SERVICE); }
    static boolean hasBarkEndpoint() throws Exception { return exists(BARK_SERVICE); }

    static void saveBarkEndpoint(String barkKeyOrUrl) throws Exception {
        String normalized = MobilePushNotifier.normalizeBarkPushUrl(barkKeyOrUrl);
        char[] chars = normalized.toCharArray();
        try {
            writeSecret(BARK_SERVICE, chars);
        } finally {
            Arrays.fill(chars, '\0');
        }
    }

    static String loadBarkEndpoint() throws Exception {
        byte[] data = readSecret(BARK_SERVICE);
        try {
            return new String(data, StandardCharsets.US_ASCII).trim();
        } finally {
            Arrays.fill(data, (byte) 0);
        }
    }

    static void deleteBarkEndpoint() throws Exception {
        if (IS_MAC) {
            macRun("delete", null, BARK_SERVICE);
        } else if (IS_WIN) {
            Files.deleteIfExists(winVaultFile(BARK_SERVICE));
        } else {
            Files.deleteIfExists(portableVaultFile(BARK_SERVICE));
        }
    }

    static void saveXCredentials(TwitterPublisher.XCredentials creds) throws Exception {
        if (creds == null || !creds.isComplete())
            throw new IllegalArgumentException("请完整填写 X API Key、API Secret、Access Token 与 Access Token Secret。");
        String packed = creds.apiKey().trim() + "\t" + creds.apiSecret().trim() + "\t"
            + creds.accessToken().trim() + "\t" + creds.accessTokenSecret().trim();
        char[] chars = packed.toCharArray();
        try {
            writeSecret(X_AUTH_SERVICE, chars);
        } finally {
            Arrays.fill(chars, '\0');
        }
    }

    static TwitterPublisher.XCredentials loadXCredentials() throws Exception {
        byte[] data = readSecret(X_AUTH_SERVICE);
        try {
            String[] parts = new String(data, StandardCharsets.US_ASCII).split("\t", -1);
            if (parts.length != 4) throw new IllegalStateException("本机存储的 X API 凭据格式损坏。");
            return new TwitterPublisher.XCredentials(parts[0], parts[1], parts[2], parts[3]);
        } finally {
            Arrays.fill(data, (byte) 0);
        }
    }

    static void deleteXCredentials() throws Exception {
        if (IS_MAC) {
            macRun("delete", null, X_AUTH_SERVICE);
        } else if (IS_WIN) {
            Files.deleteIfExists(winVaultFile(X_AUTH_SERVICE));
        } else {
            Files.deleteIfExists(portableVaultFile(X_AUTH_SERVICE));
        }
    }

    private static boolean exists(String service) throws Exception {
        if (IS_MAC) return macExists(service);
        if (IS_WIN) return Files.isRegularFile(winVaultFile(service));
        return Files.isRegularFile(portableVaultFile(service));
    }

    private static void writeSecret(String service, char[] secret) throws Exception {
        byte[] raw = toAsciiBytes(secret);
        try {
            if (IS_MAC) {
                macRun("save", raw, service);
            } else if (IS_WIN) {
                winSaveDpapi(service, raw);
            } else {
                portableSaveAes(service, raw);
            }
        } finally {
            Arrays.fill(raw, (byte) 0);
        }
    }

    private static byte[] readSecret(String service) throws Exception {
        if (IS_MAC) return macRun("get", null, service);
        if (IS_WIN) return winLoadDpapi(service);
        return portableLoadAes(service);
    }

    private static byte[] toAsciiBytes(char[] chars) {
        byte[] out = new byte[chars.length];
        for (int i = 0; i < chars.length; i++) {
            if (chars[i] > 0x7f) {
                Arrays.fill(out, (byte) 0);
                throw new IllegalArgumentException("凭据只支持 ASCII 字符。");
            }
            out[i] = (byte) chars[i];
        }
        return out;
    }

    private static String slotFileName(String service) {
        return switch (service) {
            case WALLET_SERVICE -> "wallet";
            case RPC_SERVICE -> "rpc";
            case API_SERVICE -> "etherscan";
            case X_AUTH_SERVICE -> "xauth";
            case BARK_SERVICE -> "bark";
            default -> throw new IllegalArgumentException("Unsupported service: " + service);
        };
    }

    // ==================== macOS Keychain Backend ====================

    private static Path locateMacHelper() {
        try {
            CodeSource source = WalletVault.class.getProtectionDomain().getCodeSource();
            if (source != null) {
                Path jarDir = Paths.get(source.getLocation().toURI()).toAbsolutePath().getParent();
                if (jarDir != null) {
                    Path bundled = jarDir.resolve("alpha-keychain-helper");
                    if (Files.isExecutable(bundled)) return bundled;
                    Path devTarget = jarDir.resolve("app-input").resolve("alpha-keychain-helper");
                    if (Files.isExecutable(devTarget)) return devTarget;
                }
            }
        } catch (Exception ignored) {}
        Path cwdHelper = Paths.get("target", "app-input", "alpha-keychain-helper").toAbsolutePath();
        if (Files.isExecutable(cwdHelper)) return cwdHelper;
        Path homeHelper = Paths.get(System.getProperty("user.home"), ".alphadesk", "bin", "alpha-keychain-helper");
        return homeHelper;
    }

    private static boolean macExists(String service) throws Exception {
        Path helper = locateMacHelper();
        if (!Files.isExecutable(helper)) return false;
        Process process = new ProcessBuilder(helper.toString(), "exists", service).start();
        try {
            process.getOutputStream().close();
            if (!process.waitFor(30, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new IllegalStateException("查询 macOS 钥匙串超时。");
            }
            if (process.exitValue() == 0) return true;
            if (process.exitValue() == 2) return false;
            throw new IllegalStateException(new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8).trim());
        } finally {
            process.destroy();
        }
    }

    private static byte[] macRun(String action, byte[] input, String service) throws Exception {
        Path helper = locateMacHelper();
        if (!Files.isExecutable(helper)) {
            throw new IllegalStateException("缺少 macOS 钥匙串辅助组件（alpha-keychain-helper），请使用完整 .app 客户端或先执行 ./build-mac.sh 编译。");
        }
        Process process = new ProcessBuilder(helper.toString(), action, service).start();
        try {
            try {
                if (input != null) process.getOutputStream().write(input);
            } finally {
                process.getOutputStream().close();
            }
            if (!process.waitFor(120, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new IllegalStateException("等待 macOS 钥匙串响应超时。");
            }
            byte[] out = process.getInputStream().readAllBytes();
            String error = new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            if (process.exitValue() != 0) {
                Arrays.fill(out, (byte) 0);
                throw new IllegalStateException(error.isEmpty() ? "macOS 钥匙串操作失败。" : error);
            }
            return out;
        } finally {
            process.destroy();
        }
    }

    // ==================== Windows DPAPI Backend ====================

    private static Path winVaultFile(String service) {
        String localAppData = System.getenv("LOCALAPPDATA");
        Path root = (localAppData != null && !localAppData.isBlank())
            ? Paths.get(localAppData)
            : Paths.get(System.getProperty("user.home"), "AppData", "Local");
        return root.resolve("AlphaDesk").resolve("vault").resolve(slotFileName(service) + ".dpapi");
    }

    private static void winSaveDpapi(String service, byte[] raw) throws Exception {
        Path target = winVaultFile(service);
        Files.createDirectories(target.getParent());
        String ps = "$ErrorActionPreference='Stop'; Add-Type -AssemblyName System.Security; "
            + "$ms=New-Object System.IO.MemoryStream; [Console]::OpenStandardInput().CopyTo($ms); $raw=$ms.ToArray(); "
            + "$ent=[System.Text.Encoding]::UTF8.GetBytes('AlphaDesk:'+$env:ALPHADESK_SVC); "
            + "$enc=[System.Security.Cryptography.ProtectedData]::Protect($raw,$ent,[System.Security.Cryptography.DataProtectionScope]::CurrentUser); "
            + "[System.Array]::Clear($raw,0,$raw.Length); "
            + "[System.IO.File]::WriteAllBytes($env:ALPHADESK_FILE,$enc)";
        ProcessBuilder pb = new ProcessBuilder(
            "powershell.exe", "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden", "-Command", ps
        );
        pb.environment().put("ALPHADESK_SVC", service);
        pb.environment().put("ALPHADESK_FILE", target.toAbsolutePath().toString());
        Process proc = pb.start();
        try {
            try {
                proc.getOutputStream().write(raw);
            } finally {
                proc.getOutputStream().close();
            }
            if (!proc.waitFor(30, TimeUnit.SECONDS)) {
                proc.destroyForcibly();
                throw new IllegalStateException("Windows DPAPI 保存超时。");
            }
            if (proc.exitValue() != 0) {
                String err = new String(proc.getErrorStream().readAllBytes(), StandardCharsets.UTF_8).trim();
                throw new IllegalStateException("Windows DPAPI 加密保存失败：" + err);
            }
        } finally {
            proc.destroy();
        }
    }

    private static byte[] winLoadDpapi(String service) throws Exception {
        Path target = winVaultFile(service);
        if (!Files.isRegularFile(target)) {
            throw new IllegalStateException("Windows 凭据库中尚未保存该项，请先导入。");
        }
        String ps = "$ErrorActionPreference='Stop'; Add-Type -AssemblyName System.Security; "
            + "$enc=[System.IO.File]::ReadAllBytes($env:ALPHADESK_FILE); "
            + "$ent=[System.Text.Encoding]::UTF8.GetBytes('AlphaDesk:'+$env:ALPHADESK_SVC); "
            + "$raw=[System.Security.Cryptography.ProtectedData]::Unprotect($enc,$ent,[System.Security.Cryptography.DataProtectionScope]::CurrentUser); "
            + "$out=[Console]::OpenStandardOutput(); $out.Write($raw,0,$raw.Length); $out.Flush(); "
            + "[System.Array]::Clear($raw,0,$raw.Length)";
        ProcessBuilder pb = new ProcessBuilder(
            "powershell.exe", "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden", "-Command", ps
        );
        pb.environment().put("ALPHADESK_SVC", service);
        pb.environment().put("ALPHADESK_FILE", target.toAbsolutePath().toString());
        Process proc = pb.start();
        try {
            proc.getOutputStream().close();
            if (!proc.waitFor(30, TimeUnit.SECONDS)) {
                proc.destroyForcibly();
                throw new IllegalStateException("Windows DPAPI 读取超时。");
            }
            byte[] out = proc.getInputStream().readAllBytes();
            if (proc.exitValue() != 0) {
                Arrays.fill(out, (byte) 0);
                String err = new String(proc.getErrorStream().readAllBytes(), StandardCharsets.UTF_8).trim();
                throw new IllegalStateException("Windows DPAPI 解密失败：" + err);
            }
            return out;
        } finally {
            proc.destroy();
        }
    }

    // ==================== Portable AES-256-GCM Fallback (Linux / Other) ====================

    private static Path portableVaultDir() {
        String customDir = System.getProperty("alphadesk.vault.dir");
        if (customDir != null && !customDir.isBlank()) return Paths.get(customDir);
        return Paths.get(System.getProperty("user.home"), ".alphadesk", "vault");
    }

    private static Path portableVaultFile(String service) {
        return portableVaultDir().resolve(slotFileName(service) + ".aes");
    }

    private static byte[] portableMasterSalt() throws Exception {
        Path dir = portableVaultDir();
        Files.createDirectories(dir);
        Path saltFile = dir.resolve(".vault-key");
        if (Files.isRegularFile(saltFile)) {
            byte[] existing = Files.readAllBytes(saltFile);
            if (existing.length == 32) return existing;
        }
        byte[] generated = new byte[32];
        new SecureRandom().nextBytes(generated);
        Files.write(saltFile, generated, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        restrictOwnerOnly(saltFile);
        return generated;
    }

    private static SecretKeySpec derivePortableKey(String service, byte[] fileSalt) throws Exception {
        byte[] master = portableMasterSalt();
        try {
            char[] material = (System.getProperty("user.name", "user") + ":" + service).toCharArray();
            byte[] combinedSalt = new byte[master.length + fileSalt.length];
            System.arraycopy(master, 0, combinedSalt, 0, master.length);
            System.arraycopy(fileSalt, 0, combinedSalt, master.length, fileSalt.length);
            PBEKeySpec spec = new PBEKeySpec(material, combinedSalt, 120_000, 256);
            Arrays.fill(material, '\0');
            byte[] keyBytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
            spec.clearPassword();
            return new SecretKeySpec(keyBytes, "AES");
        } finally {
            Arrays.fill(master, (byte) 0);
        }
    }

    static void portableSaveAes(String service, byte[] raw) throws Exception {
        Path file = portableVaultFile(service);
        Files.createDirectories(file.getParent());
        SecureRandom rng = new SecureRandom();
        byte[] salt = new byte[16];
        byte[] iv = new byte[12];
        rng.nextBytes(salt);
        rng.nextBytes(iv);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, derivePortableKey(service, salt), new GCMParameterSpec(128, iv));
        cipher.updateAAD(service.getBytes(StandardCharsets.UTF_8));
        byte[] ct = cipher.doFinal(raw);
        byte[] blob = new byte[4 + salt.length + iv.length + ct.length];
        blob[0] = 'A'; blob[1] = 'D'; blob[2] = 'V'; blob[3] = 1;
        System.arraycopy(salt, 0, blob, 4, salt.length);
        System.arraycopy(iv, 0, blob, 20, iv.length);
        System.arraycopy(ct, 0, blob, 32, ct.length);
        Files.write(file, blob, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        restrictOwnerOnly(file);
    }

    static byte[] portableLoadAes(String service) throws Exception {
        Path file = portableVaultFile(service);
        if (!Files.isRegularFile(file)) throw new IllegalStateException("本地凭据库中尚未保存该项。");
        byte[] blob = Files.readAllBytes(file);
        if (blob.length <= 48 || blob[0] != 'A' || blob[1] != 'D' || blob[2] != 'V' || blob[3] != 1)
            throw new IllegalStateException("加密凭据文件已损坏或版本不兼容。");
        byte[] salt = Arrays.copyOfRange(blob, 4, 20);
        byte[] iv = Arrays.copyOfRange(blob, 20, 32);
        byte[] ct = Arrays.copyOfRange(blob, 32, blob.length);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, derivePortableKey(service, salt), new GCMParameterSpec(128, iv));
        cipher.updateAAD(service.getBytes(StandardCharsets.UTF_8));
        return cipher.doFinal(ct);
    }

    private static void restrictOwnerOnly(Path path) {
        try {
            Files.setPosixFilePermissions(path, EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
        } catch (Exception ignored) {}
    }
}
