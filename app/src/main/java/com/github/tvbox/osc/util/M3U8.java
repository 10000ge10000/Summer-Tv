package com.github.tvbox.osc.util;

import com.github.tvbox.osc.util.hls.HlsAdRules;
import com.github.tvbox.osc.util.hls.PlaylistFilter;

import java.util.List;

/**
 * HLS 清单去广告入口：委托至强证据过滤器 {@link PlaylistFilter}。
 * 保留 {@link #isAd(String)} 与 {@link #purify(String, String)} 签名兼容既有调用。
 */
public class M3U8 {
    private static final String TAG_DISCONTINUITY = "#EXT-X-DISCONTINUITY";
    private static final String TAG_MEDIA_DURATION = "#EXTINF";
    private static final String TAG_ENDLIST = "#EXT-X-ENDLIST";
    private static final String TAG_KEY = "#EXT-X-KEY";

    public static int currentAdCount;

    public static boolean isAd(String regex) {
        if (regex == null) return false;
        return regex.contains(TAG_DISCONTINUITY)
                || regex.contains(TAG_MEDIA_DURATION)
                || regex.contains(TAG_ENDLIST)
                || regex.contains(TAG_KEY)
                || isDouble(regex);
    }

    public static String purify(String tsUrlPre, String m3u8content) {
        return purify(tsUrlPre, m3u8content, null, false);
    }

    public static String purify(String baseUrl, String m3u8content, String sourceKey, boolean preserveTimeline) {
        currentAdCount = 0;
        if (m3u8content == null || m3u8content.isEmpty()) return null;
        if (!m3u8content.trim().startsWith("#EXTM3U")) return null;
        HlsAdRules.SiteRule rule = HlsAdRules.matchRule(sourceKey, baseUrl);
        List<String> hostRegex = HlsAdRules.getHostRegexRules(baseUrl);
        PlaylistFilter.FilterResult result = PlaylistFilter.filterPlaylist(
                m3u8content, baseUrl, rule, hostRegex, preserveTimeline);
        if (!result.modified) {
            return null;
        }
        currentAdCount = result.removedSegments;
        LOG.i("PlaylistFilter removed " + result.removedSegments + " segs ("
                + String.format(java.util.Locale.ROOT, "%.1fs", result.removedSeconds)
                + ") evidence=" + result.evidence);
        return PlaylistFilter.absolutizePlaylist(result.text, baseUrl);
    }

    private static boolean isDouble(String ad) {
        try {
            return Double.parseDouble(ad) != 0;
        } catch (Exception e) {
            return false;
        }
    }
}
