package com.github.tvbox.osc.util.hls;

import android.content.Context;

import com.github.tvbox.osc.util.VideoParseRuler;
import com.google.gson.Gson;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * HLS 去插播广告强证据规则与静态错配记录配置。
 *
 * <p>优先从内置 {@code assets/playback_rules.json} 读取，异常或非 Android 单测环境自动回退内置默认规则，
 * 并自动叠加 TVBox 远程配置中 {@link VideoParseRuler#getHostsRegex()} 的 host 正则。
 */
public final class HlsAdRules {

    public static final double MAIN_SHARE = 0.80;
    public static final double MAX_DROP_RATIO = 0.15;
    public static final double MAX_RUN_SECONDS = 90.0;
    public static final double DEFAULT_FOREIGN_MAX_SEC = 60.0;
    public static final double FINGERPRINT_TOLERANCE = 0.04;

    private static final String ASSET_PATH = "playback_rules.json";

    public static final class GlobalConfig {
        public double mainShare = MAIN_SHARE;
        public double maxDropRatio = MAX_DROP_RATIO;
        public double maxRunSeconds = MAX_RUN_SECONDS;
        public double defaultForeignMaxSec = DEFAULT_FOREIGN_MAX_SEC;
        public double fingerprintTolerance = FINGERPRINT_TOLERANCE;
    }

    public static final class SiteRule {
        public String sourceKey;
        public List<String> sourceKeyAliases;
        public List<String> hostKeywords;
        public List<String> adPaths;
        public List<List<Double>> fingerprints;
        public List<String> excludedRecordIds;

        public SiteRule() {
        }

        public SiteRule(String sourceKey, List<String> hostKeywords, List<String> adPaths,
                        List<List<Double>> fingerprints, List<String> excludedRecordIds) {
            this(sourceKey, null, hostKeywords, adPaths, fingerprints, excludedRecordIds);
        }

        public SiteRule(String sourceKey, List<String> sourceKeyAliases, List<String> hostKeywords,
                        List<String> adPaths, List<List<Double>> fingerprints, List<String> excludedRecordIds) {
            this.sourceKey = sourceKey;
            this.sourceKeyAliases = sourceKeyAliases;
            this.hostKeywords = hostKeywords;
            this.adPaths = adPaths;
            this.fingerprints = fingerprints;
            this.excludedRecordIds = excludedRecordIds;
        }
    }

    public static final class RuleBundle {
        public int version = 1;
        public GlobalConfig global = new GlobalConfig();
        public List<SiteRule> sites = new ArrayList<>();
    }

    private static volatile RuleBundle bundle = buildFallbackBundle();
    private static volatile Map<String, SiteRule> bySourceKey = indexBySourceKey(bundle);
    private static volatile Set<String> staticExcludedKeys = indexExcluded(bundle);

    private HlsAdRules() {
    }

    public static void init(Context context) {
        if (context == null) return;
        try (InputStream is = context.getAssets().open(ASSET_PATH);
             BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line).append('\n');
            }
            RuleBundle parsed = new Gson().fromJson(sb.toString(), RuleBundle.class);
            applyBundleIfValid(parsed);
        } catch (Throwable ignored) {
            // 资产缺失或格式异常时保持内置兜底规则
        }
    }

    static boolean applyBundleIfValid(RuleBundle newBundle) {
        if (newBundle == null || newBundle.sites == null || newBundle.sites.isEmpty()) {
            return false;
        }
        Map<String, SiteRule> indexed = indexBySourceKey(newBundle);
        if (indexed.isEmpty()) {
            return false;
        }
        newBundle.global = sanitizeGlobal(newBundle.global);
        bundle = newBundle;
        bySourceKey = indexed;
        staticExcludedKeys = indexExcluded(newBundle);
        return true;
    }

    private static GlobalConfig sanitizeGlobal(GlobalConfig g) {
        GlobalConfig out = g == null ? new GlobalConfig() : g;
        if (out.mainShare <= 0 || out.mainShare > 1.0) out.mainShare = MAIN_SHARE;
        if (out.maxDropRatio <= 0 || out.maxDropRatio > 1.0) out.maxDropRatio = MAX_DROP_RATIO;
        if (out.maxRunSeconds <= 0) out.maxRunSeconds = MAX_RUN_SECONDS;
        if (out.defaultForeignMaxSec <= 0) out.defaultForeignMaxSec = DEFAULT_FOREIGN_MAX_SEC;
        if (out.fingerprintTolerance <= 0) out.fingerprintTolerance = FINGERPRINT_TOLERANCE;
        return out;
    }

    public static GlobalConfig globalConfig() {
        RuleBundle b = bundle;
        return b != null && b.global != null ? b.global : new GlobalConfig();
    }

    /** 根据 sourceKey 与 URL host 匹配最合适的站点强证据规则；始终合并全局通用的 /video/adjump/ 路径规则。 */
    public static SiteRule matchRule(String sourceKey, String url) {
        SiteRule matched = null;
        if (sourceKey != null && !sourceKey.isEmpty()) {
            matched = bySourceKey.get(sourceKey.toLowerCase(Locale.ROOT));
        }
        if (matched == null && url != null && !url.isEmpty()) {
            String lowerUrl = url.toLowerCase(Locale.ROOT);
            RuleBundle b = bundle;
            if (b != null && b.sites != null) {
                for (SiteRule rule : b.sites) {
                    if (rule == null || rule.hostKeywords == null) continue;
                    for (String kw : rule.hostKeywords) {
                        if (kw != null && !kw.isEmpty() && lowerUrl.contains(kw.toLowerCase(Locale.ROOT))) {
                            matched = rule;
                            break;
                        }
                    }
                    if (matched != null) break;
                }
            }
        }
        if (matched != null) return matched;
        // 兜底通用规则：保留已验证的 /video/adjump/ 路径前缀
        return DEFAULT_GENERIC_RULE;
    }

    /** 查询远程配置 VideoParseRuler 中对应 URL 的 host 正则规则。 */
    public static List<String> getHostRegexRules(String url) {
        if (url == null || url.isEmpty()) return Collections.emptyList();
        try {
            HashMap<String, ArrayList<String>> map = VideoParseRuler.getHostsRegex();
            if (map == null || map.isEmpty()) return Collections.emptyList();
            for (Map.Entry<String, ArrayList<String>> entry : map.entrySet()) {
                String host = entry.getKey();
                if (host != null && !host.isEmpty() && url.contains(host)) {
                    ArrayList<String> list = entry.getValue();
                    if (list != null && !list.isEmpty()) {
                        return new ArrayList<>(list);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return Collections.emptyList();
    }

    public static boolean isStaticExcluded(String sourceKey, String vodId) {
        if (sourceKey == null || vodId == null) return false;
        return staticExcludedKeys.contains(excludeKey(sourceKey, vodId));
    }

    static String excludeKey(String sourceKey, String vodId) {
        return sourceKey.trim().toLowerCase(Locale.ROOT) + "#" + vodId.trim();
    }

    private static final SiteRule DEFAULT_GENERIC_RULE = new SiteRule(
            "_default",
            Collections.<String>emptyList(),
            Collections.singletonList("/video/adjump/"),
            Collections.<List<Double>>emptyList(),
            Collections.<String>emptyList()
    );

    private static RuleBundle buildFallbackBundle() {
        RuleBundle b = new RuleBundle();
        b.global = new GlobalConfig();
        b.sites = new ArrayList<>();
        b.sites.add(new SiteRule(
                "bfzy",
                listOf("bfzy", "bfengbf", "baofeng"),
                listOf("/video/adjump/"),
                Collections.<List<Double>>emptyList(),
                Collections.<String>emptyList()
        ));
        b.sites.add(new SiteRule(
                "dyttzy",
                listOf("dytt", "dianyingtiantang", "vipdytt"),
                listOf("/video/adjump/"),
                listOfList(
                        new double[]{5.567, 2.933, 5.7, 3.333, 1.533},
                        new double[]{6.667, 2.133, 3.233, 3.733}
                ),
                Collections.<String>emptyList()
        ));
        b.sites.add(new SiteRule(
                "ffzy",
                listOf("ffzy", "feifan"),
                listOf("/video/adjump/"),
                listOfList(
                        new double[]{4.866667, 3.333333, 5.6, 2.866667, 2.966667},
                        new double[]{6.033333, 3.333333, 5.766667, 2.233333}
                ),
                Collections.<String>emptyList()
        ));
        b.sites.add(new SiteRule(
                "360zy",
                listOf("zy360"),
                listOf("360zy", "360zycdn"),
                listOf("/video/adjump/"),
                listOfList(
                        new double[]{5.0, 5.0, 5.0, 2.567}
                ),
                Collections.<String>emptyList()
        ));
        b.sites.add(new SiteRule(
                "lzzy",
                listOf("lzi"),
                listOf("lzi", "lzzy", "liangzi"),
                listOf("/video/adjump/"),
                Collections.<List<Double>>emptyList(),
                Collections.<String>emptyList()
        ));
        b.sites.add(new SiteRule(
                "hongniu",
                listOf("hongniuzy"),
                listOf("hongniu", "hnts", "ymuuy"),
                listOf("/video/adjump/"),
                Collections.<List<Double>>emptyList(),
                listOf("71759")
        ));
        return b;
    }

    private static Map<String, SiteRule> indexBySourceKey(RuleBundle b) {
        Map<String, SiteRule> map = new HashMap<>();
        if (b != null && b.sites != null) {
            for (SiteRule r : b.sites) {
                if (r == null) continue;
                if (r.sourceKey != null && !r.sourceKey.trim().isEmpty()) {
                    map.put(r.sourceKey.trim().toLowerCase(Locale.ROOT), r);
                }
                if (r.sourceKeyAliases != null) {
                    for (String alias : r.sourceKeyAliases) {
                        if (alias != null && !alias.trim().isEmpty()) {
                            map.put(alias.trim().toLowerCase(Locale.ROOT), r);
                        }
                    }
                }
            }
        }
        return map;
    }

    private static Set<String> indexExcluded(RuleBundle b) {
        Set<String> set = new HashSet<>();
        if (b != null && b.sites != null) {
            for (SiteRule r : b.sites) {
                if (r == null || r.excludedRecordIds == null) continue;
                for (String id : r.excludedRecordIds) {
                    if (id == null || id.trim().isEmpty()) continue;
                    if (r.sourceKey != null && !r.sourceKey.trim().isEmpty()) {
                        set.add(excludeKey(r.sourceKey, id));
                    }
                    if (r.sourceKeyAliases != null) {
                        for (String alias : r.sourceKeyAliases) {
                            if (alias != null && !alias.trim().isEmpty()) {
                                set.add(excludeKey(alias, id));
                            }
                        }
                    }
                }
            }
        }
        return set;
    }

    private static List<String> listOf(String... items) {
        List<String> list = new ArrayList<>(items.length);
        Collections.addAll(list, items);
        return list;
    }

    private static List<List<Double>> listOfList(double[]... seqs) {
        List<List<Double>> out = new ArrayList<>(seqs.length);
        for (double[] seq : seqs) {
            List<Double> row = new ArrayList<>(seq.length);
            for (double v : seq) row.add(v);
            out.add(row);
        }
        return out;
    }
}
