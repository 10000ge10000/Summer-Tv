package com.github.tvbox.osc.util.hls;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.google.gson.Gson;

import org.junit.Test;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * HLS 强证据去插播广告（PlaylistFilter）单元测试：
 * 覆盖 8 类高风险守卫、5 类强证据、双重安全上限以及 AES-128 加密正片插播明文广告的隐式 IV 修复。
 */
public class PlaylistFilterTest {

    private static final String BASE = "https://cdn.example.com/vod/ep1/index.m3u8";

    private static String buildRegularSegments(int count, double dur, String prefix) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < count; i++) {
            sb.append("#EXTINF:").append(dur).append(",\n");
            sb.append(prefix).append(String.format("%04d.ts", i)).append("\n");
        }
        return sb.toString();
    }

    @Test
    public void guardsSkipHighRiskPlaylists() {
        // 1. 分离音轨 / 字幕轨
        String masterWithAudio = "#EXTM3U\n"
                + "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a1\",NAME=\"zh\",URI=\"audio.m3u8\"\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=2000000,AUDIO=\"a1\"\n"
                + "video.m3u8\n";
        assertTrue(PlaylistFilter.hasSynchronizedTracks(masterWithAudio));
        String vod = "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:6\n"
                + buildRegularSegments(10, 6.0, "seg/") + "#EXT-X-ENDLIST\n";
        PlaylistFilter.FilterResult syncRes = PlaylistFilter.filterPlaylist(vod, BASE, null, null, true);
        assertFalse(syncRes.modified);
        assertEquals("synchronized-tracks", syncRes.reason);

        // 2. 直播流（无 ENDLIST）
        String live = "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:6\n" + buildRegularSegments(6, 6.0, "seg/");
        assertEquals("live-playlist", PlaylistFilter.filterPlaylist(live, BASE, null, null, false).reason);

        // 3. Master Playlist
        assertEquals("master-playlist", PlaylistFilter.filterPlaylist(masterWithAudio, BASE, null, null, false).reason);

        // 4. SAMPLE-AES 加密
        String sampleAes = "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"k.key\"\n"
                + buildRegularSegments(6, 6.0, "seg/") + "#EXT-X-ENDLIST\n";
        assertEquals("unsupported-encryption", PlaylistFilter.filterPlaylist(sampleAes, BASE, null, null, false).reason);

        // 5. LL-HLS / fMP4 (#EXT-X-MAP)
        String fmp4 = "#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-MAP:URI=\"init.mp4\"\n"
                + buildRegularSegments(6, 6.0, "seg/") + "#EXT-X-ENDLIST\n";
        assertEquals("ll-hls-or-fmp4", PlaylistFilter.filterPlaylist(fmp4, BASE, null, null, false).reason);

        // 6. 锚定时间轴 (#EXT-X-PROGRAM-DATE-TIME)
        String anchored = "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-PROGRAM-DATE-TIME:2026-01-01T00:00:00Z\n"
                + buildRegularSegments(6, 6.0, "seg/") + "#EXT-X-ENDLIST\n";
        assertEquals("anchored-timeline", PlaylistFilter.filterPlaylist(anchored, BASE, null, null, false).reason);

        // 7. BYTERANGE
        String byterange = "#EXTM3U\n#EXT-X-VERSION:4\n#EXT-X-BYTERANGE:1000@0\n"
                + buildRegularSegments(6, 6.0, "seg/") + "#EXT-X-ENDLIST\n";
        assertEquals("byterange", PlaylistFilter.filterPlaylist(byterange, BASE, null, null, false).reason);

        // 8. 字幕清单 (.vtt)
        String vtt = "#EXTM3U\n#EXT-X-VERSION:3\n#EXTINF:6.0,\n0.vtt\n#EXTINF:6.0,\n1.vtt\n#EXTINF:6.0,\n2.vtt\n#EXT-X-ENDLIST\n";
        assertEquals("subtitle-playlist", PlaylistFilter.filterPlaylist(vtt, BASE, null, null, false).reason);
    }

    @Test
    public void removesClosedCueOutAndIgnoresUnclosedCueOut() {
        String closed = "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:6\n"
                + buildRegularSegments(15, 6.0, "main/")
                + "#EXT-X-CUE-OUT:12\n"
                + "#EXTINF:6.0,\nad/a1.ts\n#EXTINF:6.0,\nad/a2.ts\n"
                + "#EXT-X-CUE-IN\n"
                + buildRegularSegments(15, 6.0, "main/p2_")
                + "#EXT-X-ENDLIST\n";
        PlaylistFilter.FilterResult r = PlaylistFilter.filterPlaylist(closed, BASE, null, null, false);
        assertTrue(r.modified);
        assertEquals(2, r.removedSegments);
        assertTrue(r.evidence.contains(PlaylistFilter.Evidence.CUE));
        assertFalse(r.text.contains("ad/a1.ts"));

        // 未闭合 CUE-OUT 不误删
        String unclosed = "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:6\n"
                + buildRegularSegments(15, 6.0, "main/")
                + "#EXT-X-CUE-OUT:12\n"
                + buildRegularSegments(2, 6.0, "main/tail_")
                + "#EXT-X-ENDLIST\n";
        PlaylistFilter.FilterResult r2 = PlaylistFilter.filterPlaylist(unclosed, BASE, null, null, false);
        assertFalse(r2.modified);
    }

    @Test
    public void removesPpvodMarkerAndAdPathAndFingerprintAndForeign() {
        // ppvod-ad-injected
        String ppvod = "#EXTM3U\n#EXT-X-VERSION:3\n"
                + buildRegularSegments(15, 6.0, "main/")
                + "# ppvod-ad-injected\n#EXT-X-DISCONTINUITY\n"
                + "#EXTINF:5.0,\nmain/ad1.ts\n#EXTINF:5.0,\nmain/ad2.ts\n"
                + "#EXT-X-DISCONTINUITY\n"
                + buildRegularSegments(15, 6.0, "main/p2_")
                + "#EXT-X-ENDLIST\n";
        PlaylistFilter.FilterResult rMarker = PlaylistFilter.filterPlaylist(ppvod, BASE, null, null, false);
        assertTrue(rMarker.modified);
        assertEquals(2, rMarker.removedSegments);
        assertTrue(rMarker.evidence.contains(PlaylistFilter.Evidence.MARKER));
        // 不残留成对冗余 DISCONTINUITY
        assertFalse(rMarker.text.contains("#EXT-X-DISCONTINUITY\n#EXT-X-DISCONTINUITY"));

        // adPaths (/video/adjump/)
        HlsAdRules.SiteRule pathRule = new HlsAdRules.SiteRule(
                "bfzy", null, Collections.singletonList("/video/adjump/"), null, null);
        String adjump = "#EXTM3U\n#EXT-X-VERSION:3\n"
                + buildRegularSegments(20, 6.0, "/vod/m/")
                + "#EXT-X-DISCONTINUITY\n#EXTINF:5.0,\n/video/adjump/01.ts\n#EXT-X-DISCONTINUITY\n"
                + buildRegularSegments(20, 6.0, "/vod/m/b_")
                + "#EXT-X-ENDLIST\n";
        PlaylistFilter.FilterResult rPath = PlaylistFilter.filterPlaylist(adjump, BASE, pathRule, null, false);
        assertTrue(rPath.modified);
        assertEquals(1, rPath.removedSegments);
        assertTrue(rPath.evidence.contains(PlaylistFilter.Evidence.PATH));
        assertFalse(rPath.text.contains("/video/adjump/"));

        // 40ms 容差真实非均等时长指纹（以 dyttzy 实测指纹 [5.567, 2.933, 5.7, 3.333, 1.533] 为例）
        HlsAdRules.SiteRule fpRule = HlsAdRules.matchRule("dyttzy", null);
        String fpPlaylist = "#EXTM3U\n#EXT-X-VERSION:3\n"
                + buildRegularSegments(20, 6.0, "main/")
                + "#EXT-X-DISCONTINUITY\n"
                + "#EXTINF:5.58,\nmain/fp1.ts\n"
                + "#EXTINF:2.91,\nmain/fp2.ts\n"
                + "#EXTINF:5.72,\nmain/fp3.ts\n"
                + "#EXTINF:3.31,\nmain/fp4.ts\n"
                + "#EXTINF:1.55,\nmain/fp5.ts\n"
                + "#EXT-X-DISCONTINUITY\n"
                + buildRegularSegments(20, 6.0, "main/c_")
                + "#EXT-X-ENDLIST\n";
        PlaylistFilter.FilterResult rFp = PlaylistFilter.filterPlaylist(fpPlaylist, BASE, fpRule, null, false);
        assertTrue(rFp.modified);
        assertEquals(5, rFp.removedSegments);
        assertTrue(rFp.evidence.contains(PlaylistFilter.Evidence.FINGERPRINT));

        // foreign 非主目录短块（主目录 >= 80%，非主目录 <= 60s）
        String foreign = "#EXTM3U\n#EXT-X-VERSION:3\n"
                + buildRegularSegments(18, 6.0, "https://cdn.example.com/main/")
                + "#EXT-X-DISCONTINUITY\n"
                + "#EXTINF:5.0,\nhttps://ad.other.net/promo/1.ts\n"
                + "#EXTINF:5.0,\nhttps://ad.other.net/promo/2.ts\n"
                + "#EXT-X-DISCONTINUITY\n"
                + buildRegularSegments(18, 6.0, "https://cdn.example.com/main/p2_")
                + "#EXT-X-ENDLIST\n";
        PlaylistFilter.FilterResult rForeign = PlaylistFilter.filterPlaylist(foreign, BASE, null, null, false);
        assertTrue(rForeign.modified);
        assertEquals(2, rForeign.removedSegments);
        assertTrue(rForeign.evidence.contains(PlaylistFilter.Evidence.FOREIGN));
    }

    @Test
    public void safetyLimitsAbortExcessiveRemovals() {
        // 总删片 > 15% 熔断
        HlsAdRules.SiteRule pathRule = new HlsAdRules.SiteRule(
                "s", null, Collections.singletonList("/ad/"), null, null);
        String overRatio = "#EXTM3U\n#EXT-X-VERSION:3\n"
                + buildRegularSegments(4, 6.0, "/main/")
                + "#EXT-X-DISCONTINUITY\n"
                + buildRegularSegments(2, 6.0, "/ad/")
                + "#EXT-X-ENDLIST\n";
        PlaylistFilter.FilterResult r1 = PlaylistFilter.filterPlaylist(overRatio, BASE, pathRule, null, false);
        assertFalse(r1.modified);
        assertEquals("safety-limit", r1.reason);

        // 单段连续删片 > 90s 熔断（即便总占比 < 15%）
        String longRun = "#EXTM3U\n#EXT-X-VERSION:3\n"
                + buildRegularSegments(100, 10.0, "/main/")
                + "#EXT-X-DISCONTINUITY\n"
                + buildRegularSegments(10, 10.0, "/ad/") // 100s > 90s
                + "#EXT-X-DISCONTINUITY\n"
                + buildRegularSegments(100, 10.0, "/main/b_")
                + "#EXT-X-ENDLIST\n";
        PlaylistFilter.FilterResult r2 = PlaylistFilter.filterPlaylist(longRun, BASE, pathRule, null, false);
        assertFalse(r2.modified);
        assertEquals("ad-block-too-long", r2.reason);
    }

    @Test
    public void aes128EncryptedMainWithPlaintextAdFixesImplicitIvAndSequence() {
        // 场景 A：仅删片头明文广告 → 上调 MEDIA-SEQUENCE，不需逐片注入 IV
        HlsAdRules.SiteRule rule = new HlsAdRules.SiteRule(
                "s", null, Collections.singletonList("/ad/"), null, null);
        String headAd = "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-MEDIA-SEQUENCE:10\n"
                + "#EXTINF:5.0,\n/ad/0.ts\n"
                + "#EXT-X-DISCONTINUITY\n"
                + "#EXT-X-KEY:METHOD=AES-128,URI=\"key.bin\"\n"
                + buildRegularSegments(20, 6.0, "/main/")
                + "#EXT-X-ENDLIST\n";
        PlaylistFilter.FilterResult rHead = PlaylistFilter.filterPlaylist(headAd, BASE, rule, null, false);
        assertTrue(rHead.modified);
        assertTrue(rHead.text.contains("#EXT-X-MEDIA-SEQUENCE:11"));
        assertFalse(rHead.text.contains("IV=0x"));

        // 场景 B：片中插播明文广告（METHOD=NONE）后恢复 AES-128 隐式 IV 正片 → 对空洞后每片显式注入 32 位原始序号 IV
        String midAd = "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-MEDIA-SEQUENCE:0\n"
                + "#EXT-X-KEY:METHOD=AES-128,URI=\"key.bin\"\n"
                + buildRegularSegments(15, 6.0, "/main/a_") // origSeq 0..14
                + "#EXT-X-DISCONTINUITY\n"
                + "#EXT-X-KEY:METHOD=NONE\n"
                + "#EXTINF:5.0,\n/ad/1.ts\n"                  // origSeq 15 (被删)
                + "#EXTINF:5.0,\n/ad/2.ts\n"                  // origSeq 16 (被删)
                + "#EXT-X-DISCONTINUITY\n"
                + "#EXT-X-KEY:METHOD=AES-128,URI=\"key.bin\"\n"
                + buildRegularSegments(15, 6.0, "/main/b_") // origSeq 17..31
                + "#EXT-X-ENDLIST\n";
        PlaylistFilter.FilterResult rMid = PlaylistFilter.filterPlaylist(midAd, BASE, rule, null, false);
        assertTrue(rMid.modified);
        assertEquals(2, rMid.removedSegments);
        assertFalse(rMid.text.contains("/ad/1.ts"));
        // 空洞后的第 1 片原序号为 17 (0x11)
        assertTrue(rMid.text.contains("IV=0x00000000000000000000000000000011"));
        // 空洞后的第 2 片原序号为 18 (0x12)
        assertTrue(rMid.text.contains("IV=0x00000000000000000000000000000012"));
        // 确认单 DISCONTINUITY 合并
        assertFalse(rMid.text.contains("#EXT-X-DISCONTINUITY\n#EXT-X-DISCONTINUITY"));

        // 验证 extractFirstSegment 能正确提取 AES-128 Key URL 与隐式 IV
        PlaylistFilter.FirstSegment fs = PlaylistFilter.extractFirstSegment(rHead.text, BASE);
        assertNotNull(fs);
        assertEquals("https://cdn.example.com/vod/ep1/key.bin", fs.aesKeyUrl);
        assertNotNull(fs.aesIv);
        assertEquals(16, fs.aesIv.length);
        assertEquals(11, fs.aesIv[15] & 0xFF);
        assertFalse(fs.sealed);
    }

    @Test
    public void trailingCueInBeforeEndlistAndLeadingBlankLineFiltered() {
        String m3u8 = "\n\n#EXTM3U\n#EXT-X-VERSION:3\n"
                + buildRegularSegments(20, 6.0, "main_")
                + "#EXT-X-CUE-OUT:DURATION=10\n"
                + "#EXTINF:5.0,\nad_tail_1.ts\n"
                + "#EXTINF:5.0,\nad_tail_2.ts\n"
                + "#EXT-X-CUE-IN\n"
                + "#EXT-X-ENDLIST\n";
        PlaylistFilter.FilterResult res = PlaylistFilter.filterPlaylist(m3u8, BASE, null, null, false);
        assertTrue(res.modified);
        assertEquals(2, res.removedSegments);
        assertTrue(res.evidence.contains(PlaylistFilter.Evidence.CUE));
        assertFalse(res.text.contains("ad_tail_1.ts"));
        assertFalse(res.text.contains("ad_tail_2.ts"));
    }

    @Test
    public void uniformDurationDiscontinuityBlocksNotFalselyRemovedByBuiltinRules() {
        List<String> siteKeys = Arrays.asList("bfzy", "dyttzy", "ffzy", "360zy", "lzzy", "hongniu");
        double[][] uniformCases = new double[][]{
                {5.0, 4},
                {4.0, 5},
                {6.0, 4},
                {3.333333, 6},
                {6.666667, 3}
        };

        for (String siteKey : siteKeys) {
            HlsAdRules.SiteRule rule = HlsAdRules.matchRule(siteKey, null);
            assertNotNull(rule);
            assertEquals(siteKey, rule.sourceKey);

            // 确保内置规则不含全等时长指纹
            if (rule.fingerprints != null) {
                for (List<Double> fp : rule.fingerprints) {
                    assertTrue("fingerprint must have at least 2 segments", fp.size() >= 2);
                    double first = fp.get(0);
                    boolean allEqual = true;
                    for (int i = 1; i < fp.size(); i++) {
                        if (Math.abs(fp.get(i) - first) > 1e-6) {
                            allEqual = false;
                            break;
                        }
                    }
                    assertFalse("uniform fingerprint forbidden for " + siteKey + ": " + fp, allEqual);
                }
            }

            // 均等 5.0s / 4.0s / 6.0s 等正常正片 Discontinuity 块不得被内置规则误删
            for (double[] c : uniformCases) {
                double dur = c[0];
                int segCount = (int) c[1];
                String playlist = "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:7\n"
                        + buildRegularSegments(20, 6.0, "main/")
                        + "#EXT-X-DISCONTINUITY\n"
                        + buildRegularSegments(segCount, dur, "main/mid_")
                        + "#EXT-X-DISCONTINUITY\n"
                        + buildRegularSegments(20, 6.0, "main/p2_")
                        + "#EXT-X-ENDLIST\n";
                PlaylistFilter.FilterResult res = PlaylistFilter.filterPlaylist(playlist, BASE, rule, null, false);
                assertFalse("uniform " + dur + "s x" + segCount + " block falsely removed by " + siteKey, res.modified);
                assertEquals(0, res.removedSegments);
            }
        }

        // 静态黑名单生效验证（同时覆盖规则主键与 default_config_fast.json 中的真实 sourceKey）
        assertTrue(HlsAdRules.isStaticExcluded("hongniu", "71759"));
        assertTrue(HlsAdRules.isStaticExcluded("hongniuzy", "71759"));
        assertFalse(HlsAdRules.isStaticExcluded("hongniu", "71760"));
        assertFalse(HlsAdRules.isStaticExcluded("hongniuzy", "71760"));

        // 内置配置真实 sourceKey 别名命中验证
        assertEquals("360zy", HlsAdRules.matchRule("zy360", null).sourceKey);
        assertEquals("lzzy", HlsAdRules.matchRule("lzi", null).sourceKey);
        assertEquals("hongniu", HlsAdRules.matchRule("hongniuzy", null).sourceKey);
    }

    @Test
    public void assetPlaybackRulesJsonMatchesFallbackAndHitsRealFingerprints() throws Exception {
        File assetFile = new File("src/main/assets/playback_rules.json");
        assertTrue("playback_rules.json must exist at " + assetFile.getAbsolutePath(), assetFile.isFile());
        HlsAdRules.RuleBundle parsed;
        try (InputStreamReader reader = new InputStreamReader(new FileInputStream(assetFile), StandardCharsets.UTF_8)) {
            parsed = new Gson().fromJson(reader, HlsAdRules.RuleBundle.class);
        }
        assertNotNull(parsed);
        assertNotNull(parsed.global);
        HlsAdRules.GlobalConfig fbGlobal = HlsAdRules.globalConfig();
        assertEquals(fbGlobal.mainShare, parsed.global.mainShare, 1e-6);
        assertEquals(fbGlobal.maxDropRatio, parsed.global.maxDropRatio, 1e-6);
        assertEquals(fbGlobal.maxRunSeconds, parsed.global.maxRunSeconds, 1e-6);
        assertEquals(fbGlobal.defaultForeignMaxSec, parsed.global.defaultForeignMaxSec, 1e-6);
        assertEquals(fbGlobal.fingerprintTolerance, parsed.global.fingerprintTolerance, 1e-6);

        assertNotNull(parsed.sites);
        assertEquals(6, parsed.sites.size());

        for (HlsAdRules.SiteRule jsonRule : parsed.sites) {
            HlsAdRules.SiteRule fallbackRule = HlsAdRules.matchRule(jsonRule.sourceKey, null);
            assertNotNull(fallbackRule);
            assertEquals(jsonRule.sourceKey, fallbackRule.sourceKey);
            assertEquals(jsonRule.sourceKeyAliases, fallbackRule.sourceKeyAliases);
            assertEquals(jsonRule.hostKeywords, fallbackRule.hostKeywords);
            assertEquals(jsonRule.adPaths, fallbackRule.adPaths);
            assertEquals(jsonRule.fingerprints, fallbackRule.fingerprints);
            assertEquals(jsonRule.excludedRecordIds, fallbackRule.excludedRecordIds);
        }

        // 验证空/损坏的 RuleBundle 不会覆盖现有有效规则
        assertFalse(HlsAdRules.applyBundleIfValid(null));
        assertFalse(HlsAdRules.applyBundleIfValid(new HlsAdRules.RuleBundle()));
        HlsAdRules.RuleBundle broken = new HlsAdRules.RuleBundle();
        broken.sites.add(new HlsAdRules.SiteRule());
        assertFalse(HlsAdRules.applyBundleIfValid(broken));
        assertTrue(HlsAdRules.isStaticExcluded("hongniuzy", "71759"));

        // 验证全部实测非均等指纹命中（含 zy360 别名路由）
        assertFingerprintHit("dyttzy", new double[]{6.667, 2.133, 3.233, 3.733});
        assertFingerprintHit("ffzy", new double[]{4.866667, 3.333333, 5.6, 2.866667, 2.966667});
        assertFingerprintHit("ffzy", new double[]{6.033333, 3.333333, 5.766667, 2.233333});
        assertFingerprintHit("zy360", new double[]{5.0, 5.0, 5.0, 2.57});
    }

    private static void assertFingerprintHit(String sourceKey, double[] durations) {
        HlsAdRules.SiteRule rule = HlsAdRules.matchRule(sourceKey, null);
        StringBuilder adBlock = new StringBuilder();
        for (int i = 0; i < durations.length; i++) {
            adBlock.append("#EXTINF:").append(durations[i]).append(",\n");
            adBlock.append("main/ad_").append(i).append(".ts\n");
        }
        String playlist = "#EXTM3U\n#EXT-X-VERSION:3\n"
                + buildRegularSegments(20, 6.0, "main/")
                + "#EXT-X-DISCONTINUITY\n"
                + adBlock
                + "#EXT-X-DISCONTINUITY\n"
                + buildRegularSegments(20, 6.0, "main/p2_")
                + "#EXT-X-ENDLIST\n";
        PlaylistFilter.FilterResult res = PlaylistFilter.filterPlaylist(playlist, BASE, rule, null, false);
        assertTrue("expected fingerprint hit for " + sourceKey, res.modified);
        assertEquals(durations.length, res.removedSegments);
        assertTrue(res.evidence.contains(PlaylistFilter.Evidence.FINGERPRINT));
    }
}
