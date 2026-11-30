package com.github.tvbox.osc.util;

import com.github.tvbox.osc.util.hls.HlsAdRules;
import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import com.orhanobut.hawk.Hawk;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 双轨作品级错配排除存储（静态黑名单 + 本机 Hawk 动态排除）。
 *
 * <p>仅保存在本机（Hawk 键 {@code work_exclusions}），不上传：
 * 上限 200 部作品，每部最多 30 条记录，单条记录 30 天自动过期。
 * 提供全排除保护：当某作品的全部候选都被排除时自动放行，避免死锁无片可看。
 */
public final class WorkExclusionStore {

    public interface Storage {
        String read();

        void write(String json);
    }

    public interface Clock {
        long nowMs();
    }

    public interface RecordExtractor<T> {
        String sourceKey(T item);

        String vodId(T item);
    }

    public static final class FilterOutcome<T> {
        public final List<T> items;
        public final boolean allExcludedFallback;

        public FilterOutcome(List<T> items, boolean allExcludedFallback) {
            this.items = items;
            this.allExcludedFallback = allExcludedFallback;
        }
    }

    static final class WorkEntry {
        long updatedAt;
        Map<String, Long> records = new HashMap<>(); // "sourceKey#vodId" -> excludedAtMs
    }

    private static final String HAWK_KEY = "work_exclusions";
    public static final int MAX_WORKS = 200;
    public static final int MAX_RECORDS_PER_WORK = 30;
    public static final long EXPIRE_MS = 30L * 24 * 60 * 60 * 1000;

    private static final Gson GSON = new Gson();
    private static final WorkExclusionStore INSTANCE = new WorkExclusionStore(new HawkStorage(), System::currentTimeMillis);

    private final Storage storage;
    private final Clock clock;
    private Map<String, WorkEntry> cache;

    public WorkExclusionStore(Storage storage, Clock clock) {
        this.storage = storage;
        this.clock = clock == null ? System::currentTimeMillis : clock;
    }

    public static WorkExclusionStore get() {
        return INSTANCE;
    }

    public static void excludeForWork(String workTitle, String sourceKey, String vodId) {
        INSTANCE.exclude(workTitle, sourceKey, vodId);
    }

    public static boolean isExcluded(String workTitle, String sourceKey, String vodId) {
        return INSTANCE.checkExcluded(workTitle, sourceKey, vodId);
    }

    public static void clearForWork(String workTitle) {
        INSTANCE.clearWork(workTitle);
    }

    public synchronized void exclude(String workTitle, String sourceKey, String vodId) {
        String wk = workKey(workTitle);
        String rk = recordKey(sourceKey, vodId);
        if (wk.isEmpty() || rk.isEmpty()) return;

        long now = clock.nowMs();
        Map<String, WorkEntry> map = loadLocked(now);
        WorkEntry entry = map.get(wk);
        if (entry == null) {
            entry = new WorkEntry();
            map.put(wk, entry);
        }
        entry.records.put(rk, now);
        entry.updatedAt = now;

        trimRecordsLocked(entry);
        trimWorksLocked(map);
        saveLocked(map);
    }

    public synchronized boolean checkExcluded(String workTitle, String sourceKey, String vodId) {
        if (HlsAdRules.isStaticExcluded(sourceKey, vodId)) {
            return true;
        }
        String wk = workKey(workTitle);
        String rk = recordKey(sourceKey, vodId);
        if (wk.isEmpty() || rk.isEmpty()) return false;

        long now = clock.nowMs();
        Map<String, WorkEntry> map = loadLocked(now);
        WorkEntry entry = map.get(wk);
        if (entry == null || entry.records == null) return false;
        Long excludedAt = entry.records.get(rk);
        if (excludedAt == null) return false;
        if (now - excludedAt > EXPIRE_MS) {
            entry.records.remove(rk);
            if (entry.records.isEmpty()) map.remove(wk);
            saveLocked(map);
            return false;
        }
        return true;
    }

    public synchronized void clearWork(String workTitle) {
        String wk = workKey(workTitle);
        if (wk.isEmpty()) return;
        Map<String, WorkEntry> map = loadLocked(clock.nowMs());
        if (map.remove(wk) != null) {
            saveLocked(map);
        }
    }

    /**
     * 过滤某部作品的候选列表；若所有候选都被排除，自动触发全排除保护放行原列表。
     */
    public <T> FilterOutcome<T> filterWithFallback(String workTitle, List<T> candidates, RecordExtractor<T> extractor) {
        if (candidates == null || candidates.isEmpty()) {
            return new FilterOutcome<>(Collections.<T>emptyList(), false);
        }
        List<T> kept = new ArrayList<>(candidates.size());
        for (T item : candidates) {
            if (item == null) continue;
            String sk = extractor.sourceKey(item);
            String id = extractor.vodId(item);
            if (!checkExcluded(workTitle, sk, id)) {
                kept.add(item);
            }
        }
        if (kept.isEmpty()) {
            return new FilterOutcome<>(new ArrayList<>(candidates), true);
        }
        return new FilterOutcome<>(kept, false);
    }

    static String workKey(String workTitle) {
        if (workTitle == null) return "";
        return EpisodeMatcher.titleKey(workTitle).canonicalKey();
    }

    static String recordKey(String sourceKey, String vodId) {
        if (sourceKey == null || sourceKey.trim().isEmpty() || vodId == null || vodId.trim().isEmpty()) {
            return "";
        }
        return sourceKey.trim().toLowerCase(Locale.ROOT) + "#" + vodId.trim();
    }

    private Map<String, WorkEntry> loadLocked(long now) {
        if (cache == null) {
            Map<String, WorkEntry> parsed = null;
            try {
                String json = storage.read();
                if (json != null && !json.isEmpty()) {
                    parsed = GSON.fromJson(json, new TypeToken<HashMap<String, WorkEntry>>() {
                    }.getType());
                }
            } catch (Throwable ignored) {
            }
            cache = parsed == null ? new HashMap<String, WorkEntry>() : parsed;
        }
        purgeExpiredLocked(cache, now);
        return cache;
    }

    private void purgeExpiredLocked(Map<String, WorkEntry> map, long now) {
        Iterator<Map.Entry<String, WorkEntry>> wit = map.entrySet().iterator();
        while (wit.hasNext()) {
            Map.Entry<String, WorkEntry> we = wit.next();
            WorkEntry entry = we.getValue();
            if (entry == null || entry.records == null) {
                wit.remove();
                continue;
            }
            Iterator<Map.Entry<String, Long>> rit = entry.records.entrySet().iterator();
            while (rit.hasNext()) {
                Long ts = rit.next().getValue();
                if (ts == null || now - ts > EXPIRE_MS) {
                    rit.remove();
                }
            }
            if (entry.records.isEmpty()) {
                wit.remove();
            }
        }
    }

    private static void trimRecordsLocked(WorkEntry entry) {
        if (entry.records.size() <= MAX_RECORDS_PER_WORK) return;
        List<Map.Entry<String, Long>> list = new ArrayList<>(entry.records.entrySet());
        Collections.sort(list, new Comparator<Map.Entry<String, Long>>() {
            @Override
            public int compare(Map.Entry<String, Long> a, Map.Entry<String, Long> b) {
                return Long.compare(a.getValue(), b.getValue());
            }
        });
        int remove = entry.records.size() - MAX_RECORDS_PER_WORK;
        for (int i = 0; i < remove && i < list.size(); i++) {
            entry.records.remove(list.get(i).getKey());
        }
    }

    private static void trimWorksLocked(Map<String, WorkEntry> map) {
        if (map.size() <= MAX_WORKS) return;
        List<Map.Entry<String, WorkEntry>> list = new ArrayList<>(map.entrySet());
        Collections.sort(list, new Comparator<Map.Entry<String, WorkEntry>>() {
            @Override
            public int compare(Map.Entry<String, WorkEntry> a, Map.Entry<String, WorkEntry> b) {
                return Long.compare(a.getValue().updatedAt, b.getValue().updatedAt);
            }
        });
        int remove = map.size() - MAX_WORKS;
        for (int i = 0; i < remove && i < list.size(); i++) {
            map.remove(list.get(i).getKey());
        }
    }

    private void saveLocked(Map<String, WorkEntry> map) {
        try {
            storage.write(GSON.toJson(map));
        } catch (Throwable ignored) {
        }
    }

    private static final class HawkStorage implements Storage {
        @Override
        public String read() {
            try {
                return Hawk.get(HAWK_KEY, "");
            } catch (Throwable ignored) {
                return "";
            }
        }

        @Override
        public void write(String json) {
            try {
                Hawk.put(HAWK_KEY, json);
            } catch (Throwable ignored) {
            }
        }
    }
}
