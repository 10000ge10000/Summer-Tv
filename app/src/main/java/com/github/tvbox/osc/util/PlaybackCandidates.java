package com.github.tvbox.osc.util;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 进程内保存“同作品的其他站点”，供播放失败或用户点击「播错了」时自动换源。
 *
 * <p>放宽原有严格同名比较，使用 {@link EpisodeMatcher#isCompatibleWork} 兼容年番/区间站与全集站，
 * 同时防串季并过滤 {@link WorkExclusionStore} 已排除记录（含全排除保护）。
 */
public final class PlaybackCandidates {

    private static final int MAX_LISTS = 8;
    private static final Map<String, List<Candidate>> LISTS = new LinkedHashMap<>();
    private static long counter = 0;

    public static final String EXTRA_TOKEN = "candidateToken";

    public static final class Candidate {
        public final String sourceKey;
        public final String id;
        public final String name;

        public Candidate(String sourceKey, String id, String name) {
            this.sourceKey = sourceKey;
            this.id = id;
            this.name = name;
        }
    }

    private PlaybackCandidates() {
    }

    /**
     * 从已排好序的搜索结果里挑出与所选影片兼容的其他站点（保持排序），生成 token。
     * 没有其他兼容站点时返回 null。
     */
    public static <T> String put(List<T> ranked, SourceRanker.Keys<T> keys, IdOf<T> idOf, T selected) {
        return put(ranked, keys, idOf, selected, WorkExclusionStore.get());
    }

    static <T> String put(List<T> ranked, SourceRanker.Keys<T> keys, IdOf<T> idOf, T selected,
                          WorkExclusionStore exclusionStore) {
        if (ranked == null || selected == null) return null;
        String selectedTitle = keys.title(selected);
        EpisodeMatcher.TitleKey selectedKey = EpisodeMatcher.titleKey(selectedTitle);
        if (selectedKey.base.isEmpty()) return null;

        List<Candidate> allCompatible = new ArrayList<>();
        for (T item : ranked) {
            if (item == selected) continue;
            String site = keys.site(item);
            String itemId = idOf.id(item);
            if (site == null || site.equals(keys.site(selected)) || itemId == null) continue;
            String itemTitle = keys.title(item);
            EpisodeMatcher.TitleKey itemKey = EpisodeMatcher.titleKey(itemTitle);
            if (!EpisodeMatcher.isCompatibleWork(selectedKey, itemKey)) continue;
            boolean dup = false;
            for (Candidate c : allCompatible) {
                if (c.sourceKey.equals(site)) {
                    dup = true;
                    break;
                }
            }
            if (!dup) allCompatible.add(new Candidate(site, itemId, itemTitle));
        }
        if (allCompatible.isEmpty()) return null;

        List<Candidate> list = allCompatible;
        if (exclusionStore != null) {
            WorkExclusionStore.FilterOutcome<Candidate> outcome = exclusionStore.filterWithFallback(
                    selectedTitle, allCompatible, new WorkExclusionStore.RecordExtractor<Candidate>() {
                        @Override
                        public String sourceKey(Candidate item) {
                            return item.sourceKey;
                        }

                        @Override
                        public String vodId(Candidate item) {
                            return item.id;
                        }
                    });
            list = outcome.items;
        }
        if (list.isEmpty()) return null;

        synchronized (LISTS) {
            String token = "c" + (++counter);
            LISTS.put(token, list);
            Iterator<String> it = LISTS.keySet().iterator();
            while (LISTS.size() > MAX_LISTS && it.hasNext()) {
                it.next();
                it.remove();
            }
            return token;
        }
    }

    public interface IdOf<T> {
        String id(T item);
    }

    /** 返回副本；token 无效时返回空列表 */
    public static List<Candidate> get(String token) {
        if (token == null) return new ArrayList<>();
        synchronized (LISTS) {
            List<Candidate> list = LISTS.get(token);
            return list == null ? new ArrayList<Candidate>() : new ArrayList<>(list);
        }
    }
}
