package com.muoniumplayer.core.ncm.apple;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * webplayback 的请求体和响应解释。成功响应里经常带着空的 {@code failureType}，
 * 按子串出现就拒绝会把每一首都判成「failureType=?」。
 */
class AppleWebPlaybackStaticTest {

    private static final String STREAM = "https://aod.example/playlist.m3u8";

    @Test
    @DisplayName("空的 failureType 加上 ctrp256 资产是可播响应，不是风控拒绝")
    void emptyFailureTypeWithAssetIsPlayable() {
        String body = """
                {"failureType":"","songList":[{"songId":"1440833098","assets":[
                  {"flavor":"32:ctrp64","URL":"https://aod.example/low.m3u8"},
                  {"flavor":"28:ctrp256","URL":"%s"}]}]}
                """.formatted(STREAM);
        AppleNativeEngine.WebPlayback parsed =
                AppleNativeEngine.interpretWebPlayback(200, body, "1440833098");
        assertEquals(STREAM, parsed.streamUrl);
        assertEquals("1440833098", parsed.licenseSongId);
        assertFalse(parsed.library);
        assertNull(parsed.failure);
    }

    @Test
    @DisplayName("failureType 为 null 或 0 时同样继续取资产")
    void nullFailureTypeIsNotARefusal() {
        String body = """
                {"failureType":null,"songList":[{"songId":9,"assets":[
                  {"flavor":"28:ctrp256","URL":"%s"}]}]}
                """.formatted(STREAM);
        assertEquals(STREAM, AppleNativeEngine.interpretWebPlayback(200, body, "9").streamUrl);
    }

    @Test
    @DisplayName("非数字的 failureType 要原样报出来，不能收成问号")
    void nonNumericFailureTypeIsReported() {
        AppleNativeEngine.WebPlayback parsed = AppleNativeEngine.interpretWebPlayback(200,
                "{\"failureType\":\"-1\"}", "1");
        assertNull(parsed.streamUrl);
        assertTrue(parsed.failure.contains("failureType=-1"), parsed.failure);
        assertFalse(parsed.failure.contains("failureType=?"), parsed.failure);

        AppleNativeEngine.WebPlayback named = AppleNativeEngine.interpretWebPlayback(200,
                "{\"failureType\":\"SESSION_EXPIRED\",\"customerMessage\":\"sign in again\"}", "1");
        assertTrue(named.failure.contains("SESSION_EXPIRED"), named.failure);
        assertTrue(named.failure.contains("sign in again"), named.failure);
    }

    @Test
    @DisplayName("没有 256 时退到 ctrp64，两种都没有才算没有资产")
    void fallsBackToLowFlavor() {
        String low = """
                {"songList":[{"songId":"3","assets":[
                  {"flavor":"32:cbcp64","URL":"https://aod.example/fairplay.m3u8"},
                  {"flavor":"32:ctrp64","URL":"https://aod.example/low.m3u8"}]}]}
                """;
        assertEquals("https://aod.example/low.m3u8",
                AppleNativeEngine.interpretWebPlayback(200, low, "3").streamUrl);
        assertTrue(AppleNativeEngine.interpretWebPlayback(200,
                "{\"songList\":[{\"assets\":[{\"flavor\":\"32:cbcp64\",\"URL\":\"https://x\"}]}]}",
                "3").failure.contains("无 ctrp256"));
    }

    @Test
    @DisplayName("目录 id 的 salableAdamId 是 JSON 数字；字符串只作 1010 的备用；资料库走 universalLibraryId")
    void requestBodyMatchesTheIdKind() {
        assertEquals("{\"salableAdamId\":1440833098}",
                AppleNativeEngine.playbackBody("1440833098"));
        assertEquals("{\"salableAdamId\":\"1440833098\"}",
                AppleNativeEngine.playbackBody("1440833098", false));
        assertEquals("{\"universalLibraryId\":\"i.library\"}",
                AppleNativeEngine.playbackBody("i.library"));
        assertTrue(AppleNativeEngine.isLibraryId("l.1"));
        assertFalse(AppleNativeEngine.isLibraryId("1440833098"));
        assertTrue(AppleNativeEngine.isDecimalId("1440833098"));
        assertFalse(AppleNativeEngine.isDecimalId("0144"));
    }

    @Test
    @DisplayName("1010 要说明是商店没收到可售编号，并带上 Apple 的原文")
    void noSalableAdamIdIsExplained() {
        AppleNativeEngine.WebPlayback parsed = AppleNativeEngine.interpretWebPlayback(200,
                "{\"failureType\":\"1010\",\"customerMessage\":\"MZFinance.NoSalableAdamId_message\"}",
                "1440833098");
        assertNull(parsed.streamUrl);
        assertTrue(parsed.failure.contains("failureType=1010"), parsed.failure);
        assertTrue(parsed.failure.contains("MZFinance.NoSalableAdamId_message"), parsed.failure);
        assertFalse(parsed.terminal);
    }

    @Test
    @DisplayName("资料库曲目的许可证用响应里的目录 songId，并标 isLibrary")
    void libraryTrackLicensesUnderTheCatalogId() {
        String body = """
                {"songList":[{"songId":"555","assets":[
                  {"flavor":"28:ctrp256","URL":"%s"}]}]}
                """.formatted(STREAM);
        AppleNativeEngine.WebPlayback parsed =
                AppleNativeEngine.interpretWebPlayback(200, body, "i.mine");
        assertTrue(parsed.library);
        assertEquals("555", parsed.licenseSongId);
        assertTrue(AppleNativeEngine.licenseBody("Y2hhbGxlbmdl",
                "data:;base64,AAAA", "555", true).contains("\"isLibrary\":true"));
        assertTrue(AppleNativeEngine.licenseBody("Y2hhbGxlbmdl",
                "data:;base64,AAAA", "555", true).contains("\"adamId\":\"555\""));
    }

    @Test
    @DisplayName("播放列表取 CENC key 和整文件，FairPlay 的 skd 不算")
    void playlistPrefersWidevineAndResolvesTheFile() {
        String playlist = """
                #EXTM3U
                #EXT-X-MAP:URI="audio.mp4"
                #EXT-X-KEY:METHOD=SAMPLE-AES,URI="skd://itunes.apple.com/x",KEYFORMAT="com.apple.streamingkeydelivery"
                #EXT-X-KEY:METHOD=ISO-23001-7,URI="data:;base64,AAAAABozqhkAHa+aTGXMNg=="
                #EXTINF:6.00000,
                #EXT-X-BYTERANGE:12345@0
                audio.mp4
                """;
        AppleNativeEngine.MediaPlaylist parsed = AppleNativeEngine.parseMediaPlaylist(
                playlist, "https://aod.example/x/playlist.m3u8");
        assertNotNull(parsed);
        assertEquals("https://aod.example/x/audio.mp4", parsed.mediaUrl);
        assertEquals("data:;base64,AAAAABozqhkAHa+aTGXMNg==", parsed.keyUri);
        assertNull(AppleNativeEngine.parseMediaPlaylist("""
                #EXTM3U
                #EXT-X-KEY:METHOD=SAMPLE-AES,URI="skd://itunes.apple.com/x",KEYFORMAT="com.apple.streamingkeydelivery"
                audio.mp4
                """, "https://aod.example/playlist.m3u8"));
    }

    @Test
    @DisplayName("引号里的逗号留在 key URI 里")
    void quotedKeyUriKeepsCommas() {
        String playlist = """
                #EXTM3U
                #EXT-X-KEY:METHOD=SAMPLE-AES-CTR,KEYFORMAT="urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed",URI="data:text/plain;base64,AA=="
                media.mp4
                """;
        AppleNativeEngine.MediaPlaylist parsed = AppleNativeEngine.parseMediaPlaylist(
                playlist, "https://aod.example/playlist.m3u8");
        assertNotNull(parsed);
        assertEquals("data:text/plain;base64,AA==", parsed.keyUri);
        assertEquals("https://aod.example/media.mp4", parsed.mediaUrl);
    }
}
