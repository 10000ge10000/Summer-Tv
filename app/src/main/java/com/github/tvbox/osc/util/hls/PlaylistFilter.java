package com.github.tvbox.osc.util.hls;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * HLS 强证据去插播广告过滤器（纯 Java，无 Android 依赖）。
 *
 * <p>执行顺序：8 类高风险前置守卫 → 5 类强证据标记（CUE / ppvod 标记 / adPaths / 时长指纹 / foreign 非主目录短块）
 * + 可选远程 host 正则 → 双重安全上限（总删片 ≤ 15%、单段连续删片 ≤ 90s）
 * → 清单重构（单 DISCONTINUITY 合并 + RFC 8216 §5.2 AES-128 隐式 IV 显式注入）。
 */
public final class PlaylistFilter {

    public enum Evidence {
        CUE,
        MARKER,
        PATH,
        FINGERPRINT,
        FOREIGN,
        HOST_REGEX
    }

    public static final class FilterResult {
        public final String text;
        public final boolean modified;
        public final String reason;
        public final int totalSegments;
        public final int removedSegments;
        public final double removedSeconds;
        public final List<Evidence> evidence;

        public FilterResult(String text, boolean modified, String reason,
                            int totalSegments, int removedSegments, double removedSeconds,
                            List<Evidence> evidence) {
            this.text = text;
            this.modified = modified;
            this.reason = reason;
            this.totalSegments = totalSegments;
            this.removedSegments = removedSegments;
            this.removedSeconds = removedSeconds;
            this.evidence = evidence == null
                    ? Collections.<Evidence>emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(evidence));
        }
    }

    public static final class FirstSegment {
        public final String url;
        public final double durationSec;
        public final String aesKeyUrl;
        public final byte[] aesIv;
        public final boolean sealed;

        public FirstSegment(String url, double durationSec, String aesKeyUrl, byte[] aesIv, boolean sealed) {
            this.url = url;
            this.durationSec = durationSec;
            this.aesKeyUrl = aesKeyUrl;
            this.aesIv = aesIv;
            this.sealed = sealed;
        }
    }

    private static final class KeyInfo {
        final String method;      // "NONE", "AES-128", or others
        final String uriRaw;
        final String uriResolved;
        final String ivHex;       // null if implicit
        final String rawLine;

        KeyInfo(String method, String uriRaw, String uriResolved, String ivHex, String rawLine) {
            this.method = method;
            this.uriRaw = uriRaw;
            this.uriResolved = uriResolved;
            this.ivHex = ivHex;
            this.rawLine = rawLine;
        }

        boolean isNone() {
            return "NONE".equalsIgnoreCase(method);
        }

        boolean isAes128() {
            return "AES-128".equalsIgnoreCase(method);
        }

        boolean hasExplicitIv() {
            return ivHex != null && !ivHex.isEmpty();
        }

        String emitLine(long origSeq, boolean forceExplicitIv) {
            if (isNone()) {
                return "#EXT-X-KEY:METHOD=NONE";
            }
            if (!isAes128() || !forceExplicitIv || hasExplicitIv()) {
                return rawLine;
            }
            String iv = formatSeqIv(origSeq);
            if (rawLine.toUpperCase(Locale.ROOT).contains("IV=")) {
                return rawLine;
            }
            return rawLine + ",IV=" + iv;
        }
    }

    private static final class Segment {
        final int origIndex;
        final long origSeq;
        final String uriLine;
        final String resolvedUrl;
        final double durationSec;
        final String extinfLine;
        final List<String> extraTags;
        final KeyInfo effectiveKey;
        final boolean discontinuityBefore;
        final boolean ppvodMarkerBefore;
        final boolean cueOutBefore;
        final boolean cueInBefore;
        final String dirKey;
        boolean markedAd;

        Segment(int origIndex, long origSeq, String uriLine, String resolvedUrl,
                double durationSec, String extinfLine, List<String> extraTags,
                KeyInfo effectiveKey, boolean discontinuityBefore,
                boolean ppvodMarkerBefore, boolean cueOutBefore, boolean cueInBefore,
                String dirKey) {
            this.origIndex = origIndex;
            this.origSeq = origSeq;
            this.uriLine = uriLine;
            this.resolvedUrl = resolvedUrl;
            this.durationSec = durationSec;
            this.extinfLine = extinfLine;
            this.extraTags = extraTags;
            this.effectiveKey = effectiveKey;
            this.discontinuityBefore = discontinuityBefore;
            this.ppvodMarkerBefore = ppvodMarkerBefore;
            this.cueOutBefore = cueOutBefore;
            this.cueInBefore = cueInBefore;
            this.dirKey = dirKey;
        }
    }

    private static final KeyInfo KEY_NONE = new KeyInfo("NONE", null, null, null, "#EXT-X-KEY:METHOD=NONE");

    private static final Pattern EXTINF_DURATION = Pattern.compile("^#EXTINF:([0-9]+(?:\\.[0-9]+)?)");
    private static final Pattern ATTR_METHOD = Pattern.compile("METHOD=([^,\\s]+)");
    private static final Pattern ATTR_URI = Pattern.compile("URI=\"([^\"]+)\"");
    private static final Pattern ATTR_IV = Pattern.compile("IV=0[xX]([0-9a-fA-F]+)");
    private static final Pattern MEDIA_SEQ = Pattern.compile("^#EXT-X-MEDIA-SEQUENCE:(\\d+)");

    private PlaylistFilter() {
    }

    /** 检查主清单是否包含独立的音频或字幕同步轨道（#EXT-X-MEDIA:TYPE=AUDIO|SUBTITLES）。 */
    public static boolean hasSynchronizedTracks(String masterText) {
        if (masterText == null || masterText.isEmpty()) return false;
        String[] lines = splitLines(stripBom(masterText));
        for (String raw : lines) {
            String line = raw.trim();
            if (line.startsWith("#EXT-X-MEDIA:")) {
                String upper = line.toUpperCase(Locale.ROOT);
                if (upper.contains("TYPE=AUDIO") || upper.contains("TYPE=SUBTITLES")) {
                    return true;
                }
            }
        }
        return false;
    }

    public static FilterResult filterPlaylist(String rawText, String baseUrl, HlsAdRules.SiteRule siteRule,
                                              List<String> hostRegexRules, boolean preserveTimeline) {
        if (rawText == null || rawText.isEmpty()) {
            return unchanged(rawText == null ? "" : rawText, "empty", 0);
        }
        String text = stripBom(rawText);
        if (!text.trim().startsWith("#EXTM3U")) {
            return unchanged(rawText, "not-m3u8", 0);
        }
        if (preserveTimeline) {
            return unchanged(rawText, "synchronized-tracks", 0);
        }

        String[] lines = splitLines(text);
        boolean hasEndList = false;
        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                return unchanged(rawText, "master-playlist", 0);
            }
            if (line.equals("#EXT-X-ENDLIST")) {
                hasEndList = true;
            }
            if (line.startsWith("#EXT-X-SESSION-KEY:")) {
                return unchanged(rawText, "unsupported-encryption", 0);
            }
            if (line.startsWith("#EXT-X-KEY:")) {
                KeyInfo ki = parseKeyLine(line, baseUrl);
                if (!ki.isNone() && !ki.isAes128()) {
                    return unchanged(rawText, "unsupported-encryption", 0);
                }
            }
            if (line.startsWith("#EXT-X-PART:")
                    || line.startsWith("#EXT-X-PRELOAD-HINT:")
                    || line.startsWith("#EXT-X-SKIP:")
                    || line.startsWith("#EXT-X-MAP:")) {
                return unchanged(rawText, "ll-hls-or-fmp4", 0);
            }
            if (line.startsWith("#EXT-X-START:")
                    || line.startsWith("#EXT-X-PROGRAM-DATE-TIME:")
                    || line.startsWith("#EXT-X-DATERANGE:")
                    || line.startsWith("#EXT-X-DISCONTINUITY-SEQUENCE:")) {
                return unchanged(rawText, "anchored-timeline", 0);
            }
            if (line.startsWith("#EXT-X-BYTERANGE:")) {
                return unchanged(rawText, "byterange", 0);
            }
        }
        if (!hasEndList) {
            return unchanged(rawText, "live-playlist", 0);
        }

        // 解析头部与分片列表
        long baseSeq = 0;
        List<String> headerLines = new ArrayList<>();
        List<Segment> segments = new ArrayList<>();
        boolean inBody = false;

        KeyInfo currentKey = KEY_NONE;
        boolean pendingDisc = false;
        boolean pendingPpvod = false;
        boolean pendingCueOut = false;
        boolean pendingCueIn = false;
        String pendingExtinf = null;
        double pendingDuration = 0.0;
        List<String> pendingExtras = new ArrayList<>();

        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            if (line.equals("#EXT-X-ENDLIST")) {
                break;
            }
            if (line.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                Matcher m = MEDIA_SEQ.matcher(line);
                if (m.find()) {
                    try {
                        baseSeq = Long.parseLong(m.group(1));
                    } catch (NumberFormatException ignored) {
                    }
                }
                if (!inBody) {
                    headerLines.add(line);
                }
                continue;
            }
            if (line.startsWith("# ppvod-ad-injected") || line.startsWith("#ppvod-ad-injected")) {
                inBody = true;
                pendingPpvod = true;
                continue;
            }
            if (line.equals("#EXT-X-DISCONTINUITY")) {
                inBody = true;
                pendingDisc = true;
                continue;
            }
            if (line.startsWith("#EXT-X-CUE-OUT-CONT")) {
                inBody = true;
                continue;
            }
            if (line.startsWith("#EXT-X-CUE-OUT")) {
                inBody = true;
                pendingCueOut = true;
                continue;
            }
            if (line.startsWith("#EXT-X-CUE-IN")) {
                inBody = true;
                pendingCueIn = true;
                continue;
            }
            if (line.startsWith("#EXT-X-KEY:")) {
                inBody = true;
                currentKey = parseKeyLine(line, baseUrl);
                continue;
            }
            if (line.startsWith("#EXTINF:")) {
                inBody = true;
                pendingExtinf = line;
                pendingDuration = parseDuration(line);
                continue;
            }
            if (line.startsWith("#")) {
                if (!inBody) {
                    headerLines.add(line);
                } else {
                    pendingExtras.add(line);
                }
                continue;
            }

            // 媒体分片 URI
            inBody = true;
            String resolved = resolveUrl(baseUrl, line);
            if (isSubtitleUri(resolved)) {
                return unchanged(rawText, "subtitle-playlist", 0);
            }
            int idx = segments.size();
            segments.add(new Segment(
                    idx,
                    baseSeq + idx,
                    line,
                    resolved,
                    pendingDuration,
                    pendingExtinf != null ? pendingExtinf : "#EXTINF:0,",
                    pendingExtras.isEmpty() ? Collections.<String>emptyList() : new ArrayList<>(pendingExtras),
                    currentKey,
                    pendingDisc,
                    pendingPpvod,
                    pendingCueOut,
                    pendingCueIn,
                    extractDirKey(resolved)
            ));
            pendingDisc = false;
            pendingPpvod = false;
            pendingCueOut = false;
            pendingCueIn = false;
            pendingExtinf = null;
            pendingDuration = 0.0;
            pendingExtras.clear();
        }

        int totalSegs = segments.size();
        if (totalSegs < 3) {
            return unchanged(rawText, "too-few-segments", totalSegs);
        }

        HlsAdRules.GlobalConfig cfg = HlsAdRules.globalConfig();
        Set<Evidence> hitEvidences = new LinkedHashSet<>();

        // 证据 1：闭合 CUE-OUT .. CUE-IN（含紧贴 #EXT-X-ENDLIST 的片尾 CUE-IN）
        applyCueEvidence(segments, pendingCueIn, hitEvidences);

        // 证据 2：# ppvod-ad-injected 紧随的块
        applyPpvodMarkerEvidence(segments, hitEvidences);

        // 证据 3：adPaths 目录前缀
        if (siteRule != null && siteRule.adPaths != null && !siteRule.adPaths.isEmpty()) {
            applyAdPathEvidence(segments, siteRule.adPaths, hitEvidences);
        }

        // 按 DISCONTINUITY 分块，供指纹、foreign 与 hostRegex 使用
        List<List<Segment>> blocks = splitDiscontinuityBlocks(segments);

        // 证据 4：独立 DISCONTINUITY 块内的时长指纹（40ms 容差）
        if (siteRule != null && siteRule.fingerprints != null && !siteRule.fingerprints.isEmpty()) {
            applyFingerprintEvidence(blocks, siteRule.fingerprints, cfg.fingerprintTolerance, hitEvidences);
        }

        // 证据 5：foreign 非主目录短块（主目录占比 >= 80%，块内全非主目录且 <= 60s）
        applyForeignEvidence(segments, blocks, cfg.mainShare, cfg.defaultForeignMaxSec, hitEvidences);

        // 证据 6：叠加远程 VideoParseRuler host 正则
        if (hostRegexRules != null && !hostRegexRules.isEmpty()) {
            applyHostRegexEvidence(blocks, hostRegexRules, hitEvidences);
        }

        // 统计删除结果并执行双重安全上限检查
        double totalSeconds = 0.0;
        double removedSeconds = 0.0;
        int removedCount = 0;
        double currentRunSec = 0.0;
        double maxRunSec = 0.0;

        for (Segment s : segments) {
            totalSeconds += s.durationSec;
            if (s.markedAd) {
                removedCount++;
                removedSeconds += s.durationSec;
                currentRunSec += s.durationSec;
                if (currentRunSec > maxRunSec) {
                    maxRunSec = currentRunSec;
                }
            } else {
                currentRunSec = 0.0;
            }
        }

        if (removedCount == 0) {
            return unchanged(rawText, "clean", totalSegs);
        }
        if (removedCount >= totalSegs) {
            return unchanged(rawText, "safety-limit", totalSegs);
        }
        if (maxRunSec > cfg.maxRunSeconds) {
            return unchanged(rawText, "ad-block-too-long", totalSegs);
        }
        if (totalSeconds > 0 && (removedSeconds / totalSeconds) > cfg.maxDropRatio) {
            return unchanged(rawText, "safety-limit", totalSegs);
        }

        // 重构清单：合并冗余 DISCONTINUITY 并修复 AES-128 隐式 IV
        String rebuilt = rebuildPlaylist(headerLines, segments, baseSeq);
        return new FilterResult(rebuilt, true, "filtered", totalSegs, removedCount, removedSeconds,
                new ArrayList<>(hitEvidences));
    }

    /** 从清单中提取第一个媒体分片及其加密信息（供探源与 SPS 解析）。 */
    public static FirstSegment extractFirstSegment(String playlistText, String baseUrl) {
        if (playlistText == null || playlistText.isEmpty()) return null;
        String[] lines = splitLines(stripBom(playlistText));
        long mediaSeq = 0;
        KeyInfo currentKey = KEY_NONE;
        double pendingDuration = 0.0;

        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            if (line.startsWith("#EXT-X-STREAM-INF:")) return null;
            if (line.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                Matcher m = MEDIA_SEQ.matcher(line);
                if (m.find()) {
                    try {
                        mediaSeq = Long.parseLong(m.group(1));
                    } catch (NumberFormatException ignored) {
                    }
                }
                continue;
            }
            if (line.startsWith("#EXT-X-KEY:")) {
                currentKey = parseKeyLine(line, baseUrl);
                continue;
            }
            if (line.startsWith("#EXTINF:")) {
                pendingDuration = parseDuration(line);
                continue;
            }
            if (line.startsWith("#")) {
                continue;
            }
            String url = resolveUrl(baseUrl, line);
            if (currentKey.isNone()) {
                return new FirstSegment(url, pendingDuration, null, null, false);
            }
            if (currentKey.isAes128() && currentKey.uriResolved != null) {
                byte[] iv = currentKey.hasExplicitIv()
                        ? parseHexIv(currentKey.ivHex)
                        : sequenceToIv(mediaSeq);
                return new FirstSegment(url, pendingDuration, currentKey.uriResolved, iv, false);
            }
            return new FirstSegment(url, pendingDuration, null, null, true);
        }
        return null;
    }

    /** 将清单内所有相对路径（媒体 URI、KEY URI、MAP URI、MEDIA URI）转为绝对 URL。 */
    public static String absolutizePlaylist(String text, String baseUrl) {
        if (text == null || text.isEmpty() || baseUrl == null || baseUrl.isEmpty()) {
            return text == null ? "" : text;
        }
        String[] lines = splitLines(stripBom(text));
        StringBuilder sb = new StringBuilder(text.length() + 256);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.isEmpty()) continue;
            if (line.startsWith("#EXT-X-KEY:") || line.startsWith("#EXT-X-MAP:") || line.startsWith("#EXT-X-MEDIA:")) {
                sb.append(absolutizeUriAttribute(line, baseUrl)).append('\n');
            } else if (line.startsWith("#")) {
                sb.append(line).append('\n');
            } else {
                sb.append(resolveUrl(baseUrl, line)).append('\n');
            }
        }
        return sb.toString();
    }

    private static void applyCueEvidence(List<Segment> segments, boolean trailingCueIn, Set<Evidence> hitEvidences) {
        int cueStart = -1;
        List<int[]> closedRanges = new ArrayList<>();
        for (int i = 0; i < segments.size(); i++) {
            Segment s = segments.get(i);
            if (s.cueOutBefore) {
                cueStart = i;
            }
            if (s.cueInBefore && cueStart >= 0) {
                if (i > cueStart) {
                    closedRanges.add(new int[]{cueStart, i - 1});
                }
                cueStart = -1;
            }
        }
        if (cueStart >= 0 && trailingCueIn && cueStart < segments.size()) {
            closedRanges.add(new int[]{cueStart, segments.size() - 1});
        }
        // 未闭合的 CUE-OUT 放弃不删
        if (!closedRanges.isEmpty()) {
            boolean marked = false;
            for (int[] range : closedRanges) {
                for (int i = range[0]; i <= range[1]; i++) {
                    segments.get(i).markedAd = true;
                    marked = true;
                }
            }
            if (marked) hitEvidences.add(Evidence.CUE);
        }
    }

    private static void applyPpvodMarkerEvidence(List<Segment> segments, Set<Evidence> hitEvidences) {
        boolean marked = false;
        int n = segments.size();
        for (int i = 0; i < n; i++) {
            if (!segments.get(i).ppvodMarkerBefore) continue;
            segments.get(i).markedAd = true;
            marked = true;
            for (int j = i + 1; j < n; j++) {
                if (segments.get(j).discontinuityBefore) break;
                segments.get(j).markedAd = true;
            }
        }
        if (marked) hitEvidences.add(Evidence.MARKER);
    }

    private static void applyAdPathEvidence(List<Segment> segments, List<String> adPaths, Set<Evidence> hitEvidences) {
        boolean marked = false;
        for (Segment s : segments) {
            String path = extractPathLower(s.resolvedUrl);
            for (String adPath : adPaths) {
                if (adPath != null && !adPath.isEmpty() && path.contains(adPath.toLowerCase(Locale.ROOT))) {
                    s.markedAd = true;
                    marked = true;
                    break;
                }
            }
        }
        if (marked) hitEvidences.add(Evidence.PATH);
    }

    private static List<List<Segment>> splitDiscontinuityBlocks(List<Segment> segments) {
        List<List<Segment>> blocks = new ArrayList<>();
        List<Segment> cur = new ArrayList<>();
        for (Segment s : segments) {
            if (s.discontinuityBefore && !cur.isEmpty()) {
                blocks.add(cur);
                cur = new ArrayList<>();
            }
            cur.add(s);
        }
        if (!cur.isEmpty()) {
            blocks.add(cur);
        }
        return blocks;
    }

    private static void applyFingerprintEvidence(List<List<Segment>> blocks, List<List<Double>> fingerprints,
                                                 double tolerance, Set<Evidence> hitEvidences) {
        // 至少要有多个块才视为独立 DISCONTINUITY 块
        if (blocks.size() <= 1) return;
        boolean marked = false;
        for (List<Segment> block : blocks) {
            for (List<Double> fp : fingerprints) {
                if (fp == null || fp.size() != block.size()) continue;
                boolean match = true;
                for (int i = 0; i < fp.size(); i++) {
                    Double expected = fp.get(i);
                    if (expected == null || Math.abs(block.get(i).durationSec - expected) > tolerance) {
                        match = false;
                        break;
                    }
                }
                if (match) {
                    for (Segment s : block) s.markedAd = true;
                    marked = true;
                    break;
                }
            }
        }
        if (marked) hitEvidences.add(Evidence.FINGERPRINT);
    }

    private static void applyForeignEvidence(List<Segment> segments, List<List<Segment>> blocks,
                                             double mainShare, double foreignMaxSec, Set<Evidence> hitEvidences) {
        if (blocks.size() <= 1) return;
        Map<String, Integer> dirCounts = new HashMap<>();
        for (Segment s : segments) {
            Integer c = dirCounts.get(s.dirKey);
            dirCounts.put(s.dirKey, c == null ? 1 : c + 1);
        }
        if (dirCounts.size() <= 1) return;

        String mainDir = null;
        int mainCount = 0;
        for (Map.Entry<String, Integer> e : dirCounts.entrySet()) {
            if (e.getValue() > mainCount) {
                mainCount = e.getValue();
                mainDir = e.getKey();
            }
        }
        if (mainDir == null || (mainCount / (double) segments.size()) < mainShare) {
            return;
        }

        boolean marked = false;
        for (List<Segment> block : blocks) {
            boolean allForeign = true;
            double blockDur = 0.0;
            for (Segment s : block) {
                if (mainDir.equals(s.dirKey)) {
                    allForeign = false;
                    break;
                }
                blockDur += s.durationSec;
            }
            if (allForeign && blockDur > 0 && blockDur <= foreignMaxSec) {
                for (Segment s : block) s.markedAd = true;
                marked = true;
            }
        }
        if (marked) hitEvidences.add(Evidence.FOREIGN);
    }

    private static void applyHostRegexEvidence(List<List<Segment>> blocks, List<String> rules,
                                               Set<Evidence> hitEvidences) {
        boolean marked = false;
        for (String rule : rules) {
            if (rule == null || rule.trim().isEmpty()) continue;
            String trimmed = rule.trim();
            if (isSignedDouble(trimmed)) {
                if (blocks.size() <= 1) continue;
                boolean matchLast = trimmed.startsWith("-");
                String numPrefix = matchLast ? trimmed.substring(1) : trimmed;
                for (List<Segment> block : blocks) {
                    if (block.isEmpty()) continue;
                    double first = block.get(0).durationSec;
                    double last = block.get(block.size() - 1).durationSec;
                    double sum = 0.0;
                    for (Segment s : block) sum += s.durationSec;
                    boolean hit = matchLast
                            ? formatDur(last).startsWith(numPrefix)
                            : (formatDur(first).startsWith(numPrefix) || formatDur(sum).startsWith(numPrefix));
                    if (hit) {
                        for (Segment s : block) s.markedAd = true;
                        marked = true;
                    }
                }
            } else {
                try {
                    Pattern p = Pattern.compile(trimmed);
                    for (List<Segment> block : blocks) {
                        for (Segment s : block) {
                            if (p.matcher(s.resolvedUrl).find() || p.matcher(s.uriLine).find()) {
                                s.markedAd = true;
                                marked = true;
                            }
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        if (marked) hitEvidences.add(Evidence.HOST_REGEX);
    }

    private static String rebuildPlaylist(List<String> headerLines, List<Segment> allSegments, long origBaseSeq) {
        List<Segment> kept = new ArrayList<>(allSegments.size());
        for (Segment s : allSegments) {
            if (!s.markedAd) kept.add(s);
        }
        long newBaseSeq = kept.get(0).origSeq;

        StringBuilder sb = new StringBuilder(allSegments.size() * 64);
        boolean wroteMediaSeq = false;
        for (String h : headerLines) {
            if (h.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                sb.append("#EXT-X-MEDIA-SEQUENCE:").append(newBaseSeq).append('\n');
                wroteMediaSeq = true;
            } else {
                sb.append(h).append('\n');
            }
        }
        if (!wroteMediaSeq && newBaseSeq > 0) {
            sb.append("#EXT-X-MEDIA-SEQUENCE:").append(newBaseSeq).append('\n');
        }

        String lastEmittedKeyLine = null;
        Segment prevKept = null;
        for (int i = 0; i < kept.size(); i++) {
            Segment seg = kept.get(i);
            long newSeq = newBaseSeq + i;

            if (prevKept != null) {
                boolean hadHole = seg.origIndex > prevKept.origIndex + 1;
                if (hadHole || seg.discontinuityBefore) {
                    sb.append("#EXT-X-DISCONTINUITY\n");
                }
            }

            // RFC 8216 §5.2：如果存在片中空洞导致 newSeq != origSeq，且该分片为隐式 IV 的 AES-128 加密正片，
            // 逐片显式注入原始序号对应的 32 位 IV=0x...，防止解密花屏/失败。
            boolean needExplicitIv = (newSeq != seg.origSeq)
                    && seg.effectiveKey.isAes128()
                    && !seg.effectiveKey.hasExplicitIv();

            String keyLine = seg.effectiveKey.emitLine(seg.origSeq, needExplicitIv);
            boolean shouldEmitKey;
            if (lastEmittedKeyLine == null) {
                shouldEmitKey = !seg.effectiveKey.isNone();
            } else {
                shouldEmitKey = !keyLine.equals(lastEmittedKeyLine);
            }
            if (shouldEmitKey) {
                sb.append(keyLine).append('\n');
                lastEmittedKeyLine = keyLine;
            } else if (lastEmittedKeyLine == null) {
                lastEmittedKeyLine = keyLine;
            }

            for (String extra : seg.extraTags) {
                sb.append(extra).append('\n');
            }
            sb.append(seg.extinfLine).append('\n');
            sb.append(seg.uriLine).append('\n');
            prevKept = seg;
        }
        sb.append("#EXT-X-ENDLIST\n");
        return sb.toString();
    }

    private static FilterResult unchanged(String text, String reason, int totalSegments) {
        return new FilterResult(text, false, reason, totalSegments, 0, 0.0, Collections.<Evidence>emptyList());
    }

    private static KeyInfo parseKeyLine(String line, String baseUrl) {
        String method = "NONE";
        Matcher mm = ATTR_METHOD.matcher(line);
        if (mm.find()) {
            method = mm.group(1).trim();
        }
        String uriRaw = null;
        String uriResolved = null;
        Matcher mu = ATTR_URI.matcher(line);
        if (mu.find()) {
            uriRaw = mu.group(1);
            uriResolved = resolveUrl(baseUrl, uriRaw);
        }
        String ivHex = null;
        Matcher mi = ATTR_IV.matcher(line);
        if (mi.find()) {
            ivHex = mi.group(1);
        }
        return new KeyInfo(method, uriRaw, uriResolved, ivHex, line);
    }

    private static double parseDuration(String extinfLine) {
        Matcher m = EXTINF_DURATION.matcher(extinfLine);
        if (m.find()) {
            try {
                return Double.parseDouble(m.group(1));
            } catch (NumberFormatException ignored) {
            }
        }
        return 0.0;
    }

    private static String absolutizeUriAttribute(String line, String baseUrl) {
        Matcher m = ATTR_URI.matcher(line);
        if (!m.find()) return line;
        String raw = m.group(1);
        String resolved = resolveUrl(baseUrl, raw);
        if (resolved.equals(raw)) return line;
        return line.substring(0, m.start(1)) + resolved + line.substring(m.end(1));
    }

    static String resolveUrl(String baseUrl, String target) {
        if (target == null || target.isEmpty()) return "";
        if (target.startsWith("http://") || target.startsWith("https://")) return target;
        if (baseUrl == null || baseUrl.isEmpty()) return target;
        try {
            return URI.create(baseUrl).resolve(target).toString();
        } catch (Throwable ignored) {
            return target;
        }
    }

    private static String extractDirKey(String url) {
        if (url == null) return "";
        String clean = stripQueryAndFragment(url);
        int lastSlash = clean.lastIndexOf('/');
        return lastSlash >= 0 ? clean.substring(0, lastSlash + 1) : clean;
    }

    private static String extractPathLower(String url) {
        if (url == null) return "";
        String clean = stripQueryAndFragment(url);
        int schemeIdx = clean.indexOf("://");
        if (schemeIdx >= 0) {
            int slash = clean.indexOf('/', schemeIdx + 3);
            clean = slash >= 0 ? clean.substring(slash) : "/";
        }
        return clean.toLowerCase(Locale.ROOT);
    }

    private static boolean isSubtitleUri(String url) {
        String lower = stripQueryAndFragment(url).toLowerCase(Locale.ROOT);
        return lower.endsWith(".vtt") || lower.endsWith(".webvtt") || lower.endsWith(".ttml");
    }

    private static String stripQueryAndFragment(String url) {
        if (url == null) return "";
        int q = url.indexOf('?');
        int h = url.indexOf('#');
        int cut = -1;
        if (q >= 0 && h >= 0) cut = Math.min(q, h);
        else if (q >= 0) cut = q;
        else if (h >= 0) cut = h;
        return cut >= 0 ? url.substring(0, cut) : url;
    }

    private static String stripBom(String text) {
        if (text == null) return "";
        if (text.startsWith("\uFEFF")) return text.substring(1).trim();
        return text.trim();
    }

    private static String[] splitLines(String text) {
        return text.split("\\r?\\n");
    }

    private static boolean isSignedDouble(String s) {
        try {
            double v = Double.parseDouble(s);
            return v != 0.0;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static String formatDur(double v) {
        return String.format(Locale.ROOT, "%.6f", v);
    }

    static String formatSeqIv(long seq) {
        return String.format(Locale.ROOT, "0x%032x", seq);
    }

    static byte[] sequenceToIv(long seq) {
        byte[] iv = new byte[16];
        for (int i = 15; i >= 8; i--) {
            iv[i] = (byte) (seq & 0xFF);
            seq >>>= 8;
        }
        return iv;
    }

    static byte[] parseHexIv(String hex) {
        byte[] iv = new byte[16];
        if (hex == null || hex.isEmpty()) return iv;
        String clean = hex.trim();
        if (clean.length() > 32) {
            clean = clean.substring(clean.length() - 32);
        }
        while (clean.length() < 32) {
            clean = "0" + clean;
        }
        for (int i = 0; i < 16; i++) {
            int hi = Character.digit(clean.charAt(i * 2), 16);
            int lo = Character.digit(clean.charAt(i * 2 + 1), 16);
            if (hi < 0) hi = 0;
            if (lo < 0) lo = 0;
            iv[i] = (byte) ((hi << 4) | lo);
        }
        return iv;
    }
}
