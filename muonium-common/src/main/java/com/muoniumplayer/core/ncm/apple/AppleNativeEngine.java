package com.muoniumplayer.core.ncm.apple;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.muoniumplayer.core.ncm.apple.media.AppleSongAssembler;
import com.muoniumplayer.core.ncm.apple.protocol.AppleWidevineCdm;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 纯 Java 播放引擎：webplayback → ctrp256 流 → Widevine license → CENC 解密 →
 * JVM 重封装 → 缓存键位产物。入口 {@link #ensureLocalAudioFile} 与
 * 缓存键位契约与试听兜底链对齐，供
 * {@code CloudMusic.cachedAudioFileLocked} 的 muonium-apple:// 分派点选择优先走本引擎。
 *
 * <p>取流契约对齐网页播放器（Sonora 同一条）：{@code play.music.apple.com} 的 webPlayback，
 * 账号态放在 {@code x-apple-music-user-token}（值就是 cookies 里的 media-user-token），
 * 空的 {@code failureType} 不是拒绝。itunes 主机只在 music 主机连不上时再试一次。</p>
 *
 * <p>失败语义：返回 null 并把归因写入 {@link #lastFailureDetail()}，
 * 上层照旧走「备用引擎 → 换源 → 试听兜底」链。</p>
 */
public final class AppleNativeEngine {

    /** 网页播放器现在问的主机。itunes 那台只作连不上时的退路。 */
    static final String WEBPLAYBACK_URL =
            "https://play.music.apple.com/WebObjects/MZPlay.woa/wa/webPlayback";
    static final String WEBPLAYBACK_FALLBACK_URL =
            "https://play.itunes.apple.com/WebObjects/MZPlay.woa/wa/webPlayback";
    private static final String LICENSE_URL =
            "https://play.itunes.apple.com/WebObjects/MZPlay.woa/wa/acquireWebPlaybackLicense";
    /** Widevine 在 HLS 里的 KEYFORMAT。FairPlay 的 skd:// 不走这条。 */
    private static final String WIDEVINE_KEY_FORMAT =
            "urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed";
    private static final String FLAVOR_256 = "28:ctrp256";
    private static final String FLAVOR_64 = "32:ctrp64";
    private static final int LICENSE_TIMEOUT_MILLIS = 60_000;

    /** 同曲缓存键单飞（分键避免互堵）。 */
    private static final ConcurrentHashMap<String, Object> KEY_LOCKS = new ConcurrentHashMap<>();

    /** 产出下限:小于它的 m4a 视为坏块(截断/空流),不进缓存。 */
    static final long MIN_OUTPUT_BYTES = 512L * 1024L;

    private static volatile String lastFailureDetail = "";

    private AppleNativeEngine() {
    }

    public static String lastFailureDetail() {
        return lastFailureDetail;
    }

    private static void recordFailure(String detail) {
        lastFailureDetail = detail;
        System.err.println("[Music/Apple] 本地引擎: " + detail);
    }

    /** 内置 wvd 设备：优先用户外置路径,其次内嵌资源。返回 null 时引擎不可用。 */
    private static byte[] wvdDeviceBytes() {
        String override = AppleConfigStore.snapshot().wvdDevicePath;
        if (!override.isEmpty()) {
            try {
                return Files.readAllBytes(Path.of(override));
            } catch (IOException e) {
                recordFailure("外置 wvd 读取失败: " + e.getMessage());
                return null;
            }
        }
        try (var in = AppleNativeEngine.class.getResourceAsStream(
                "/muonium/apple/widevine_device.wvd")) {
            if (in == null) {
                recordFailure("内置 wvd 设备缺失(资源未打包)");
                return null;
            }
            return in.readAllBytes();
        } catch (IOException e) {
            recordFailure("内置 wvd 读取失败: " + e.getMessage());
            return null;
        }
    }

    /**
     * 确保缓存键位上有
     * 可播放的 .m4a;成功返回文件,失败返回 null(已记录归因)。
     */
    public static File ensureLocalAudioFile(File musicCacheDir, String cacheKey,
                                            com.muoniumplayer.core.ncm.music.dto.Music song,
                                            com.muoniumplayer.core.ncm.music.Quality quality) {
        String songId = song == null ? "" : song.getSourceId();
        if (cacheKey == null || cacheKey.isEmpty() || songId.isEmpty()) return null;
        byte[] cookies = AppleCookieSupport.cookiesFileOrNull() == null
                ? null : readCookiesQuietly();
        if (cookies == null) {
            recordFailure("cookies.txt 未导入(Apple 设置页粘贴 music.apple.com 的 cookies)");
            return null;
        }
        byte[] wvd = wvdDeviceBytes();
        if (wvd == null) return null;
        String mediaUserToken = headerSafeToken(extractMediaUserToken(cookies));
        if (mediaUserToken.isEmpty()) {
            recordFailure("cookies 里没有 media-user-token");
            return null;
        }

        Object keyLock = KEY_LOCKS.computeIfAbsent(cacheKey, k -> new Object());
        synchronized (keyLock) {
            File target = new File(musicCacheDir, cacheKey + ".m4a");
            if (target.isFile() && target.length() > MIN_OUTPUT_BYTES) {
                return target;
            }
            try {
                HttpClient client = AppleHttp.clientForPlay();
                String token = AppleTokenManager.current();
                byte[] m4a = fetchEncryptedFmp4AndAssemble(
                        client, token, mediaUserToken, songId, wvd);
                if (m4a == null) return null;
                Path tmp = target.toPath().resolveSibling(cacheKey + ".native.tmp");
                Files.write(tmp, m4a);
                Files.move(tmp, target.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                System.out.println("[Music/Apple] 本地引擎完成: " + song.getName()
                        + " (" + songId + ") → " + m4a.length + "B");
                return target;
            } catch (Exception e) {
                recordFailure(song.getName() + ": " + e.getMessage());
                return null;
            }
        }
    }

    private static byte[] readCookiesQuietly() {
        try {
            return Files.readAllBytes(AppleCookieSupport.cookiesFile().toPath());
        } catch (IOException e) {
            return null;
        }
    }

    private static String extractMediaUserToken(byte[] cookiesText) {
        // #HttpOnly_ 前缀行仍是有效 cookie；自己按 # 丢掉会把真实导出的账号态判成没登录。
        return AppleCookieSupport.parse(new String(cookiesText, StandardCharsets.UTF_8)).mediaUserToken;
    }

    /** 头值里不允许换行或引号，否则会把请求行拆开。 */
    private static String headerSafeToken(String token) {
        if (token == null) return "";
        String trimmed = token.trim();
        for (int i = 0; i < trimmed.length(); i++) {
            char ch = trimmed.charAt(i);
            if (ch <= ' ' || ch == '"' || ch == '\'') return "";
        }
        return trimmed;
    }

    // ── HTTP：账号态走 x-apple-music-user-token，JVM 被拒时回落系统 curl ────────

    private static HttpResponse<String> postJson(HttpClient client, String url,
                                                 String token, String mut, String body)
            throws IOException, InterruptedException {
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofMillis(LICENSE_TIMEOUT_MILLIS))
                .header("Authorization", "Bearer " + token)
                .header("Origin", AppleApiClient.HOMEPAGE_ORIGIN)
                .header("Referer", AppleApiClient.HOMEPAGE_ORIGIN + "/")
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .header("User-Agent", AppleHttp.USER_AGENT)
                .header("x-apple-music-user-token", mut)
                .header("media-user-token", mut)
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        return client.send(req.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** curl 兜底:POST body 经 stdin 传入,返回响应体;非 2xx 返回 null。 */
    private static String curlPostJson(String url, String token, String mut, String body)
            throws IOException, InterruptedException {
        String curl = resolveCurl();
        if (curl == null) {
            recordFailure("播放请求找不到 curl(Win10+ 自带 System32\\curl.exe)");
            return null;
        }
        Path payload = Files.createTempFile("muonium-apple-license-", ".json");
        try {
            Files.write(payload, body.getBytes(StandardCharsets.UTF_8));
            Process proc = new ProcessBuilder(curl, "-s", "--connect-timeout", "15",
                    "--max-time", "60", "-w", "\n%{http_code}", url,
                    "--data-binary", "@" + payload.toAbsolutePath(),
                    "-H", "Authorization: Bearer " + token,
                    "-H", "Origin: " + AppleApiClient.HOMEPAGE_ORIGIN,
                    "-H", "Referer: " + AppleApiClient.HOMEPAGE_ORIGIN + "/",
                    "-H", "Content-Type: application/json",
                    "-H", "Accept: application/json",
                    "-H", "User-Agent: " + AppleHttp.USER_AGENT,
                    "-H", "x-apple-music-user-token: " + mut,
                    "-H", "media-user-token: " + mut).start();
            byte[] out;
            try (var in = proc.getInputStream()) {
                out = in.readAllBytes();
            }
            String err;
            try (var ein = proc.getErrorStream()) {
                err = new String(ein.readAllBytes(), StandardCharsets.UTF_8);
            }
            if (!proc.waitFor(70, java.util.concurrent.TimeUnit.SECONDS)) {
                proc.destroyForcibly();
                recordFailure("播放请求 curl 超时");
                return null;
            }
            if (proc.exitValue() != 0) {
                recordFailure("播放请求 curl exit=" + proc.exitValue()
                        + (err.isBlank() ? "" : " stderr=" + err.trim()));
                return null;
            }
            String text = new String(out, StandardCharsets.UTF_8);
            int sep = text.lastIndexOf('\n');
            String httpCode = sep >= 0 ? text.substring(sep + 1).trim() : "";
            String respBody = sep >= 0 ? text.substring(0, sep) : text;
            if (!httpCode.startsWith("2")) {
                recordFailure("播放请求 curl HTTP " + (httpCode.isEmpty() ? "?" : httpCode)
                        + " body尾=" + respBody.substring(Math.max(0, respBody.length() - 160)));
                return null;
            }
            if (respBody.isEmpty()) {
                recordFailure("播放请求 curl HTTP " + httpCode + " 空 body");
                return null;
            }
            if (Boolean.getBoolean("apple.native.diag")) {
                System.out.println("[Music/Apple] curl http=" + httpCode
                        + " bodyLen=" + respBody.length());
            }
            return respBody;
        } finally {
            Files.deleteIfExists(payload);
        }
    }

    // ── 取流：webplayback → m3u8 → license → 整文件 ────────────────────────

    /** 一次 webplayback 的结果。streamUrl 非空才算成功。 */
    static final class WebPlayback {
        final String streamUrl;
        final String licenseSongId;
        final boolean library;
        final String failure;
        /** 换主机也不会好（曲目在这个店面不可用）。 */
        final boolean terminal;

        private WebPlayback(String streamUrl, String licenseSongId, boolean library,
                            String failure, boolean terminal) {
            this.streamUrl = streamUrl;
            this.licenseSongId = licenseSongId;
            this.library = library;
            this.failure = failure;
            this.terminal = terminal;
        }

        static WebPlayback ok(String streamUrl, String licenseSongId, boolean library) {
            return new WebPlayback(streamUrl, licenseSongId, library, null, false);
        }

        static WebPlayback fail(String failure, boolean terminal) {
            return new WebPlayback(null, null, false, failure, terminal);
        }
    }

    /** 媒体播放列表里能交给 Widevine 的那一对：物理文件 URL 与 key URI。 */
    static final class MediaPlaylist {
        final String mediaUrl;
        final String keyUri;

        MediaPlaylist(String mediaUrl, String keyUri) {
            this.mediaUrl = mediaUrl;
            this.keyUri = keyUri;
        }
    }

    /**
     * 资料库 id（{@code i.} / {@code l.} / {@code r.} / {@code p.}）不能当目录 adam id 送。
     * 目录 id 是纯数字。
     */
    static boolean isLibraryId(String songId) {
        if (songId == null || songId.length() < 3 || songId.charAt(1) != '.') return false;
        char kind = songId.charAt(0);
        return kind == 'i' || kind == 'l' || kind == 'r' || kind == 'p';
    }

    /**
     * webplayback 请求体。目录曲目的 {@code salableAdamId} 必须是 JSON 数字：
     * 带引号的字符串在 MZFinance 里绑不上 long，商店回
     * {@code failureType=1010 / MZFinance.NoSalableAdamId_message}。
     * 资料库 id 仍用 {@code universalLibraryId} 字符串。
     *
     * @param numericAdamId 目录 id 为纯数字时写成数字；false 时改写成字符串，供 1010 再试一次
     */
    static String playbackBody(String songId) {
        return playbackBody(songId, true);
    }

    static String playbackBody(String songId, boolean numericAdamId) {
        JsonObject body = new JsonObject();
        if (isLibraryId(songId)) {
            body.addProperty("universalLibraryId", songId);
        } else if (numericAdamId && isDecimalId(songId)) {
            body.addProperty("salableAdamId", Long.parseLong(songId));
        } else {
            body.addProperty("salableAdamId", songId == null ? "" : songId);
        }
        return body.toString();
    }

    static boolean isDecimalId(String songId) {
        if (songId == null || songId.isEmpty() || songId.length() > 18) return false;
        for (int i = 0; i < songId.length(); i++) {
            if (!Character.isDigit(songId.charAt(i))) return false;
        }
        return songId.charAt(0) != '0';
    }

    static String licenseBody(String challengeB64, String keyUri, String licenseSongId, boolean library) {
        JsonObject body = new JsonObject();
        body.addProperty("challenge", challengeB64);
        body.addProperty("key-system", "com.widevine.alpha");
        body.addProperty("uri", keyUri);
        body.addProperty("adamId", licenseSongId);
        body.addProperty("isLibrary", library);
        body.addProperty("user-initiated", true);
        return body.toString();
    }

    /**
     * 解释一份 webplayback 响应。空的 {@code failureType}（{@code ""}、{@code null}、{@code 0}）
     * 不是拒绝——成功响应里经常带着这个字段。非空的 failureType 才是拒绝，值按原文报出。
     */
    static WebPlayback interpretWebPlayback(int status, String body, String requestedId) {
        JsonObject json = parseObject(body);
        if (status != 200) {
            String code = failureType(json);
            return WebPlayback.fail("webplayback 拒绝(HTTP " + status + "): "
                    + describeWebplaybackFailure(code, json), "3076".equals(code));
        }
        if (json == null) {
            return WebPlayback.fail("webplayback 响应不是 JSON(HTTP 200)", false);
        }
        // 非空 failureType 先于资产：空串/null/0 不算拒绝，成功响应里就带着它们。
        String code = failureType(json);
        if (!code.isEmpty()) {
            return WebPlayback.fail("webplayback 拒绝(HTTP 200): "
                    + describeWebplaybackFailure(code, json), "3076".equals(code));
        }
        JsonObject song = firstSong(json);
        String stream = song == null ? null : selectFlavorUrl(song);
        if (stream != null) {
            return WebPlayback.ok(stream, licenseSongId(song, requestedId), isLibraryId(requestedId));
        }
        if (song == null) return WebPlayback.fail("webplayback 无 songList", false);
        return WebPlayback.fail("webplayback 无 ctrp256/ctrp64 资产", false);
    }

    /**
     * 从媒体播放列表取出 Widevine 能解的 key URI 和整文件 URL。
     * FairPlay（{@code skd://}）跳过。优先用分片 URL（BYTERANGE 指向的那个文件，
     * 不带 Range 头就是整文件），没有分片才退回 EXT-X-MAP。
     */
    static MediaPlaylist parseMediaPlaylist(String playlist, String base) {
        if (playlist == null || playlist.isEmpty()) return null;
        String keyUri = null;
        String mapUri = null;
        String mediaUri = null;
        for (String raw : playlist.split("\n")) {
            String line = raw.trim();
            if (line.startsWith("#EXT-X-KEY:")) {
                List<String[]> attributes = hlsAttributes(line.substring("#EXT-X-KEY:".length()));
                String method = attribute(attributes, "METHOD");
                String format = attribute(attributes, "KEYFORMAT");
                String uri = attribute(attributes, "URI");
                boolean cenc = WIDEVINE_KEY_FORMAT.equals(format) || "ISO-23001-7".equals(method);
                if (uri != null && cenc && !uri.startsWith("skd://")) keyUri = uri;
            } else if (line.startsWith("#EXT-X-MAP:")) {
                String uri = attribute(hlsAttributes(line.substring("#EXT-X-MAP:".length())), "URI");
                if (uri != null && !uri.isEmpty()) mapUri = uri;
            } else if (!line.isEmpty() && !line.startsWith("#") && mediaUri == null) {
                mediaUri = line;
            }
        }
        String chosen = mediaUri != null ? mediaUri : mapUri;
        if (keyUri == null || chosen == null) return null;
        return new MediaPlaylist(absoluteUrl(chosen, base), keyUri);
    }

    private static WebPlayback requestWebPlayback(HttpClient client, String token, String mut,
                                                  String songId) throws Exception {
        String numeric = playbackBody(songId, true);
        String quoted = playbackBody(songId, false);
        String[] bodies = numeric.equals(quoted) ? new String[]{numeric} : new String[]{numeric, quoted};
        String last = null;
        for (String url : new String[]{WEBPLAYBACK_URL, WEBPLAYBACK_FALLBACK_URL}) {
            for (String body : bodies) {
                HttpResponse<String> resp = null;
                IOException transport = null;
                try {
                    resp = postJson(client, url, token, mut, body);
                } catch (InterruptedException interrupted) {
                    throw interrupted;
                } catch (IOException error) {
                    transport = error;
                }
                int status;
                String answered;
                if (resp == null) {
                    answered = curlPostJson(url, token, mut, body);
                    if (answered == null) {
                        last = "webplayback 连接失败: "
                                + (transport == null ? "curl 无响应" : transport.getMessage());
                        break;
                    }
                    status = 200;
                } else {
                    status = resp.statusCode();
                    answered = resp.body();
                }
                WebPlayback parsed = interpretWebPlayback(status, answered, songId);
                if (parsed.streamUrl != null || parsed.terminal) return parsed;
                last = parsed.failure;
                // 1010 = 商店没认出 salableAdamId。数字形式被拒时再试字符串，其它拒绝换主机。
                if (parsed.failure == null || !parsed.failure.contains("failureType=1010")) break;
            }
        }
        return WebPlayback.fail(last == null ? "webplayback 无响应" : last, false);
    }

    /** 全管线:下载+解密+重封装,返回经典 m4a 字节;失败返回 null(已记录归因)。 */
    private static byte[] fetchEncryptedFmp4AndAssemble(HttpClient client, String token,
                                                        String mut, String songId,
                                                        byte[] wvd) throws Exception {
        WebPlayback playback = requestWebPlayback(client, token, mut, songId);
        if (playback.streamUrl == null) {
            recordFailure(playback.failure);
            return null;
        }
        HttpResponse<String> plResp = client.send(
                HttpRequest.newBuilder(URI.create(playback.streamUrl))
                        .timeout(Duration.ofSeconds(30))
                        .header("User-Agent", AppleHttp.USER_AGENT)
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());
        if (plResp.statusCode() != 200) {
            recordFailure("流 m3u8 HTTP " + plResp.statusCode());
            return null;
        }
        MediaPlaylist playlist = parseMediaPlaylist(plResp.body(), playback.streamUrl);
        if (playlist == null) {
            recordFailure(plResp.body().contains("skd://")
                    ? "流是 FairPlay(skd)，Widevine 解不开"
                    : "流 m3u8 无 ISO-23001-7 key 或媒体文件");
            return null;
        }
        String dataUri = playlist.keyUri;
        int comma = dataUri.indexOf(',');
        if (comma < 0 || comma == dataUri.length() - 1) {
            recordFailure("Widevine key URI 没有 key id");
            return null;
        }
        byte[] kid;
        try {
            kid = Base64.getDecoder().decode(dataUri.substring(comma + 1));
        } catch (IllegalArgumentException bad) {
            recordFailure("Widevine key id 不是 base64");
            return null;
        }

        AppleWidevineCdm cdm = AppleWidevineCdm.fromWvd(wvd, 1);
        byte[] challenge = cdm.buildLicenseChallenge(
                AppleWidevineCdm.reconstructPsshInitData(kid),
                System.currentTimeMillis() / 1000L);
        String licBody = licenseBody(Base64.getEncoder().encodeToString(challenge),
                dataUri, playback.licenseSongId, playback.library);
        String lic = null;
        int licCode = -1;
        try {
            HttpResponse<String> licResp = postJson(client, LICENSE_URL, token, mut, licBody);
            licCode = licResp.statusCode();
            if (licCode == 200 && !licResp.body().isEmpty()) lic = licResp.body();
        } catch (IOException | InterruptedException transportError) {
            // 中断位不在这里重新置上：HttpClient 抛 InterruptedException 时位已经被清掉，
            // 再置回去会让后面的 FileChannel.lock 抛 FileLockInterruptionException，
            // 这首歌的解码永远起不来。真正的取消看 PlayThread.cancelled。
            recordFailure("license JVM 直连异常: " + transportError.getMessage());
        }
        if (lic == null) {
            recordFailure("license JVM 直连 HTTP " + licCode + " 未产出,转系统 curl 兜底");
            lic = curlPostJson(LICENSE_URL, token, mut, licBody);
        }
        if (lic == null) return null;
        JsonObject licJson = parseObject(lic);
        int status = -1;
        if (licJson != null && licJson.has("status") && licJson.get("status").isJsonPrimitive()) {
            try {
                status = licJson.get("status").getAsInt();
            } catch (RuntimeException ignored) {
                status = -1;
            }
        }
        String licenseText = text(licJson, "license");
        if (status != 0 || licenseText.isEmpty()) {
            String code = failureType(licJson);
            recordFailure("license 被拒(status=" + status
                    + (code.isEmpty() ? "" : ",failureType=" + code)
                    + ";每曲一次性,重复交换/风控都会拒)");
            return null;
        }
        Map<String, String> keys = cdm.parseLicense(Base64.getDecoder().decode(licenseText));
        if (keys.isEmpty()) {
            recordFailure("license 里没有内容密钥");
            return null;
        }
        byte[] key = hexToBytes(keys.values().iterator().next());

        HttpResponse<byte[]> media = client.send(
                HttpRequest.newBuilder(URI.create(playlist.mediaUrl))
                        .timeout(Duration.ofMinutes(3))
                        .header("User-Agent", AppleHttp.USER_AGENT)
                        .header("x-apple-music-user-token", mut)
                        .GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
        if (media.statusCode() != 200) {
            recordFailure("媒体下载 HTTP " + media.statusCode());
            return null;
        }
        byte[] fmp4 = media.body();
        if (fmp4.length < MIN_OUTPUT_BYTES) {
            recordFailure("媒体文件过小(" + fmp4.length + "B)");
            return null;
        }
        // 解密由 assemble 内部按 fragment 完成(含 subsample);这里不要再过一次
        // decryptInPlace —— CTR 重复异或等于把明文重新加密,产物结构正确但音频是噪声。
        return AppleSongAssembler.assemble(fmp4, key);
    }

    private static String describeWebplaybackFailure(String code, JsonObject json) {
        if (code == null || code.isEmpty()) code = "?";
        if ("3076".equals(code)) {
            return "failureType=3076 该曲目在当前店面不可用(账号区 "
                    + AppleConfigStore.snapshot().storefront + " 与曲目店面/版权不匹配)";
        }
        if ("-1".equals(code)) {
            return "failureType=-1 会话未被接受(请到音源页重新导入 music.apple.com 的 cookies)";
        }
        if ("1010".equals(code)) {
            return "failureType=1010 商店没有收到可售曲目编号"
                    + (messageOf(json).isEmpty() ? "" : "," + messageOf(json));
        }
        String message = messageOf(json);
        if (!message.isEmpty()) {
            return "failureType=" + code + "," + message.substring(0, Math.min(80, message.length()));
        }
        return "failureType=" + code + "(可能风控/会话过期)";
    }

    private static String messageOf(JsonObject json) {
        String message = text(json, "message");
        if (message.isEmpty()) message = text(json, "customerMessage");
        return message;
    }

    /** 非空才算拒绝。空串、null、0 都是成功响应里的占位。 */
    private static String failureType(JsonObject json) {
        if (json == null || !json.has("failureType") || json.get("failureType").isJsonNull()) return "";
        JsonElement value = json.get("failureType");
        if (!value.isJsonPrimitive()) return "";
        String text;
        try {
            text = value.getAsString().trim();
        } catch (RuntimeException ignored) {
            return "";
        }
        if (text.isEmpty() || "0".equals(text) || "null".equalsIgnoreCase(text)) return "";
        return text;
    }

    private static JsonObject firstSong(JsonObject json) {
        if (!json.has("songList") || !json.get("songList").isJsonArray()) return null;
        JsonArray songs = json.getAsJsonArray("songList");
        if (songs.isEmpty() || !songs.get(0).isJsonObject()) return null;
        return songs.get(0).getAsJsonObject();
    }

    private static String selectFlavorUrl(JsonObject song) {
        if (!song.has("assets") || !song.get("assets").isJsonArray()) return null;
        String fallback = null;
        for (JsonElement element : song.getAsJsonArray("assets")) {
            if (!element.isJsonObject()) continue;
            JsonObject asset = element.getAsJsonObject();
            String flavor = text(asset, "flavor");
            String url = text(asset, "URL");
            if (url.isEmpty()) continue;
            if (FLAVOR_256.equals(flavor)) return url;
            if (FLAVOR_64.equals(flavor) && fallback == null) fallback = url;
        }
        return fallback;
    }

    private static String licenseSongId(JsonObject song, String requested) {
        if (song != null && song.has("songId") && !song.get("songId").isJsonNull()
                && song.get("songId").isJsonPrimitive()) {
            String id = song.get("songId").getAsString().trim();
            if (!id.isEmpty()) return id;
        }
        return requested == null ? "" : requested;
    }

    private static JsonObject parseObject(String body) {
        if (body == null || body.isBlank()) return null;
        try {
            JsonElement parsed = JsonParser.parseString(body);
            return parsed != null && parsed.isJsonObject() ? parsed.getAsJsonObject() : null;
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static String text(JsonObject json, String key) {
        if (json == null || !json.has(key) || json.get(key).isJsonNull() || !json.get(key).isJsonPrimitive()) {
            return "";
        }
        try {
            return json.get(key).getAsString();
        } catch (RuntimeException ignored) {
            return "";
        }
    }

    /** HLS 标签的 NAME=VALUE。引号里的逗号属于值。 */
    private static List<String[]> hlsAttributes(String line) {
        List<String[]> found = new ArrayList<>();
        String rest = line == null ? "" : line.trim();
        while (!rest.isEmpty()) {
            int eq = rest.indexOf('=');
            if (eq <= 0) break;
            String name = rest.substring(0, eq).trim();
            String tail = rest.substring(eq + 1);
            String value;
            if (tail.startsWith("\"")) {
                int end = tail.indexOf('"', 1);
                if (end < 0) {
                    value = tail.substring(1);
                    rest = "";
                } else {
                    value = tail.substring(1, end);
                    rest = tail.substring(end + 1);
                    if (rest.startsWith(",")) rest = rest.substring(1);
                }
            } else {
                int comma = tail.indexOf(',');
                if (comma < 0) {
                    value = tail;
                    rest = "";
                } else {
                    value = tail.substring(0, comma);
                    rest = tail.substring(comma + 1);
                }
            }
            found.add(new String[]{name, value});
        }
        return found;
    }

    private static String attribute(List<String[]> attributes, String name) {
        for (String[] pair : attributes) {
            if (name.equals(pair[0])) return pair[1];
        }
        return null;
    }

    private static String absoluteUrl(String url, String base) {
        if (url.startsWith("http://") || url.startsWith("https://")) return url;
        int slash = base == null ? -1 : base.lastIndexOf('/');
        if (slash < 0) return url;
        return base.substring(0, slash + 1) + url;
    }

    /** curl 可执行解析:PATH → System32(Win10+ 自带)→ Git for Windows。找不到返回 null。 */
    private static String resolveCurl() {
        for (String candidate : java.util.List.of("curl",
                "C:\\Windows\\System32\\curl.exe",
                "C:\\Program Files\\Git\\mingw64\\bin\\curl.exe")) {
            try {
                Process probe = new ProcessBuilder(candidate, "--version").start();
                if (probe.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)
                        && probe.exitValue() == 0) {
                    return candidate;
                }
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    static byte[] hexToBytes(String h) {
        byte[] o = new byte[h.length() / 2];
        for (int i = 0; i < o.length; i++) {
            o[i] = (byte) Integer.parseInt(h.substring(i * 2, i * 2 + 2), 16);
        }
        return o;
    }
}
