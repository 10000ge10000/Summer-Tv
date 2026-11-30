package com.github.tvbox.osc.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.github.tvbox.osc.util.media.VideoQuality;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * EpisodeMatcher、SiteQualityStore（分级冷却与画质分）、WorkExclusionStore 与 PlaybackCandidates 综合单元测试。
 */
public class EpisodeMatcherAndExclusionTest {

    @Test
    public void isolatesSeasonsAndSupportsAnnualEpisodeRangeAlignment() {
        // 多季隔离：第 1 季 vs 第 2 季不串季
        EpisodeMatcher.TitleKey s1 = EpisodeMatcher.titleKey("庆余年 第一季");
        EpisodeMatcher.TitleKey s2 = EpisodeMatcher.titleKey("庆余年 第二季");
        EpisodeMatcher.TitleKey plain = EpisodeMatcher.titleKey("庆余年");
        assertEquals(1, s1.season);
        assertEquals(2, s2.season);
        assertFalse(EpisodeMatcher.isCompatibleWork(s1, s2));
        assertFalse(EpisodeMatcher.isCompatibleWork(plain, s2));
        assertEquals(0, EpisodeMatcher.titleMatchScore("庆余年 第二季", "庆余年 第一季"));

        // 年番区间站（77-124 集，相对编号 第01集..第48集）↔ 全集累计站（1..124 集）双向对齐
        List<String> annualEps = new ArrayList<>();
        for (int i = 1; i <= 48; i++) annualEps.add(String.format("第%02d集", i));
        List<String> fullEps = new ArrayList<>();
        for (int i = 1; i <= 124; i++) fullEps.add(String.format("第%02d集", i));

        // 年番站第 4 集（绝对第 80 集）切到全集站 → 应定位到下标 79（第80集）
        int idxInFull = EpisodeMatcher.alignEpisode(
                "凡人修仙传 年番 第77-124集", annualEps,
                "凡人修仙传", fullEps,
                "第04集", 3, annualEps.size());
        assertEquals(79, idxInFull);

        // 全集站第 80 集切回年番站 → 应定位到下标 3（年番第04集）
        int idxInAnnual = EpisodeMatcher.alignEpisode(
                "凡人修仙传", fullEps,
                "凡人修仙传 年番 第77-124集", annualEps,
                "第80集", 79, fullEps.size());
        assertEquals(3, idxInAnnual);

        // 越界返回 -1，不错播第 1 季
        List<String> season1Only = new ArrayList<>();
        for (int i = 1; i <= 24; i++) season1Only.add("第" + i + "集");
        int outOfRange = EpisodeMatcher.alignEpisode(
                "凡人修仙传", fullEps,
                "凡人修仙传", season1Only,
                "第80集", 79, fullEps.size());
        assertEquals(-1, outOfRange);
    }

    @Test
    public void parsesResolutionNoiseExtrasAndVarietyDatesAccurately() {
        // 1080P第3集 不误判为第 1080 集
        EpisodeMatcher.EpisodeInfo ep3 = EpisodeMatcher.parseEpisode("1080P第3集");
        assertEquals(3, ep3.number);
        assertFalse(ep3.isExtra);

        // 非正片过滤：预告/花絮/PV
        List<String> mixed = Arrays.asList("第03集预告", "第03集花絮", "第03集PV", "1080P第03集");
        assertEquals(3, EpisodeMatcher.alignEpisode(mixed, "第3集", 2, 20));

        // 综艺日期唯一配对（区分上/下期）
        List<String> variety = Arrays.asList("20260501上期", "20260501下期", "20260508上期");
        assertEquals(1, EpisodeMatcher.alignEpisode(variety, "2026-05-01 下期", 0, 10));
        assertEquals(2, EpisodeMatcher.alignEpisode(variety, "20260508期上", 0, 10));
    }

    @Test
    public void siteQualityStoreSteppedCooldownAndQualityAdjustment() {
        SiteQualityStore.Stat st = new SiteQualityStore.Stat();
        long t0 = 10_000_000L;

        // 搜索短冷却：3 次 -> 5 分钟，6 次 -> 30 分钟
        SiteQualityStore.applySearchFailure(st, t0);
        SiteQualityStore.applySearchFailure(st, t0);
        assertFalse(SiteQualityStore.isSearchCircuitOpen(st, t0 + 1));
        SiteQualityStore.applySearchFailure(st, t0);
        assertTrue(SiteQualityStore.isSearchCircuitOpen(st, t0 + SiteQualityStore.SEARCH_COOLDOWN_STEP1_MS - 1));
        assertFalse(SiteQualityStore.isSearchCircuitOpen(st, t0 + SiteQualityStore.SEARCH_COOLDOWN_STEP1_MS + 1));
        // 不影响播放熔断
        assertFalse(SiteQualityStore.isCircuitOpen(st, t0 + 1));

        SiteQualityStore.applySearchFailure(st, t0);
        SiteQualityStore.applySearchFailure(st, t0);
        SiteQualityStore.applySearchFailure(st, t0); // 第 6 次
        assertTrue(SiteQualityStore.isSearchCircuitOpen(st, t0 + SiteQualityStore.SEARCH_COOLDOWN_STEP2_MS - 1));
        assertFalse(SiteQualityStore.isSearchCircuitOpen(st, t0 + SiteQualityStore.SEARCH_COOLDOWN_STEP2_MS + 1));

        // 播放阶梯冷却：3 次 30m，4 次 3h，6 次 12h
        SiteQualityStore.Stat play = new SiteQualityStore.Stat();
        SiteQualityStore.applyFailure(play, 1.0, t0);
        SiteQualityStore.applyFailure(play, 1.0, t0);
        SiteQualityStore.applyFailure(play, 1.0, t0); // 3rd -> 30m
        assertTrue(SiteQualityStore.isCircuitOpen(play, t0 + SiteQualityStore.PLAY_COOLDOWN_STEP1_MS - 1));
        assertFalse(SiteQualityStore.isCircuitOpen(play, t0 + SiteQualityStore.PLAY_COOLDOWN_STEP1_MS + 1));

        SiteQualityStore.applyFailure(play, 1.0, t0); // 4th -> 3h
        assertTrue(SiteQualityStore.isCircuitOpen(play, t0 + SiteQualityStore.PLAY_COOLDOWN_STEP2_MS - 1));
        assertFalse(SiteQualityStore.isCircuitOpen(play, t0 + SiteQualityStore.PLAY_COOLDOWN_STEP2_MS + 1));

        SiteQualityStore.applyFailure(play, 1.0, t0);
        SiteQualityStore.applyFailure(play, 1.0, t0); // 6th -> 12h
        assertTrue(SiteQualityStore.isCircuitOpen(play, t0 + SiteQualityStore.PLAY_COOLDOWN_STEP3_MS - 1));
        assertFalse(SiteQualityStore.isCircuitOpen(play, t0 + SiteQualityStore.PLAY_COOLDOWN_STEP3_MS + 1));

        // hd/sd 温和画质修正
        SiteQualityStore.Stat hdStat = new SiteQualityStore.Stat();
        SiteQualityStore.Stat sdStat = new SiteQualityStore.Stat();
        SiteQualityStore.applySuccess(hdStat, 5.0, 1000);
        SiteQualityStore.applySuccess(sdStat, 5.0, 1000);
        for (int i = 0; i < 4; i++) {
            SiteQualityStore.applyQuality(hdStat, VideoQuality.of(1920, 1080, VideoQuality.Codec.H264));
            SiteQualityStore.applyQuality(sdStat, VideoQuality.of(854, 480, VideoQuality.Codec.H264));
        }
        assertTrue(SiteQualityStore.scoreOf(hdStat, t0) > SiteQualityStore.scoreOf(sdStat, t0));
    }

    @Test
    public void workExclusionStorePersistsExpiresAndProtectsAllExcludedFallback() {
        AtomicLong now = new AtomicLong(1_000_000L);
        AtomicReference<String> mem = new AtomicReference<>("");
        WorkExclusionStore store = new WorkExclusionStore(new WorkExclusionStore.Storage() {
            @Override public String read() { return mem.get(); }
            @Override public void write(String json) { mem.set(json); }
        }, now::get);

        store.exclude("凡人修仙传", "siteA", "101");
        assertTrue(store.checkExcluded("凡人修仙传 国语版", "siteA", "101"));
        assertFalse(store.checkExcluded("凡人修仙传", "siteB", "202"));

        // 全排除保护：全部候选被排除时自动放行
        List<PlaybackCandidates.Candidate> cands = Arrays.asList(
                new PlaybackCandidates.Candidate("siteA", "101", "凡人修仙传"),
                new PlaybackCandidates.Candidate("siteB", "202", "凡人修仙传")
        );
        store.exclude("凡人修仙传", "siteB", "202");
        WorkExclusionStore.FilterOutcome<PlaybackCandidates.Candidate> out = store.filterWithFallback(
                "凡人修仙传", cands, new WorkExclusionStore.RecordExtractor<PlaybackCandidates.Candidate>() {
                    @Override public String sourceKey(PlaybackCandidates.Candidate item) { return item.sourceKey; }
                    @Override public String vodId(PlaybackCandidates.Candidate item) { return item.id; }
                });
        assertTrue(out.allExcludedFallback);
        assertEquals(2, out.items.size());

        // 超过 30 天自动过期
        now.addAndGet(WorkExclusionStore.EXPIRE_MS + 1);
        assertFalse(store.checkExcluded("凡人修仙传", "siteA", "101"));
    }

    @Test
    public void playbackCandidatesIncludesAnnualRangeVariantsAndExcludesMismatches() {
        final class CandItem {
            final String title;
            final String site;
            final String id;

            CandItem(String title, String site, String id) {
                this.title = title;
                this.site = site;
                this.id = id;
            }
        }
        SourceRanker.Keys<CandItem> keys = new SourceRanker.Keys<CandItem>() {
            @Override public String title(CandItem item) { return item.title; }
            @Override public String site(CandItem item) { return item.site; }
        };
        PlaybackCandidates.IdOf<CandItem> idOf = item -> item.id;

        AtomicReference<String> mem = new AtomicReference<>("");
        WorkExclusionStore store = new WorkExclusionStore(new WorkExclusionStore.Storage() {
            @Override public String read() { return mem.get(); }
            @Override public void write(String json) { mem.set(json); }
        }, System::currentTimeMillis);
        store.exclude("凡人修仙传", "badSite", "999");

        CandItem selected = new CandItem("凡人修仙传 年番 第77-124集", "site1", "1");
        CandItem fullSite = new CandItem("凡人修仙传", "site2", "2");
        CandItem badSite = new CandItem("凡人修仙传", "badSite", "999");
        CandItem otherWork = new CandItem("斗破苍穹", "site3", "3");

        String token = PlaybackCandidates.put(
                Arrays.asList(selected, fullSite, badSite, otherWork), keys, idOf, selected, store);
        assertNotNull(token);
        List<PlaybackCandidates.Candidate> list = PlaybackCandidates.get(token);
        assertEquals(1, list.size());
        assertEquals("site2", list.get(0).sourceKey);
    }
}
