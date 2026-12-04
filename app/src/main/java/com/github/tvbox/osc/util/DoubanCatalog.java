package com.github.tvbox.osc.util;

import android.text.TextUtils;

import com.github.tvbox.osc.bean.AbsXml;
import com.github.tvbox.osc.bean.Movie;
import com.github.tvbox.osc.bean.MovieSort;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.lzy.okgo.OkGo;
import com.lzy.okgo.callback.AbsCallback;
import com.lzy.okgo.model.Response;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 豆瓣分类片库目录与无限分页加载器。
 *
 * <p>将顶栏「电影 / 剧集 / 综艺 / 动漫 / 纪录片」与单个采集站彻底解耦：
 * <ul>
 *     <li>前 500 条走 Rexxar 推荐接口（带 {@code card_subtitle} 精准过滤防串类）；</li>
 *     <li>超过 500 条无缝续接 {@code new_search_subjects}，支持任意子分类无限向下滑动；</li>
 *     <li>所有条目均产出 {@code msearch:<片名>}，点击播放统一交由 {@link SmartSourceResolver} 全站优选。</li>
 * </ul>
 */
public final class DoubanCatalog {

    public static final String PREFIX = "douban:";
    public static final int PAGE_SIZE = 20;
    private static final int REXXAR_LIMIT = 500;
    private static final String MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36";

    public interface PageCallback {
        void onSuccess(AbsXml data);

        void onError(boolean timeout);
    }

    private DoubanCatalog() {
    }

    public static boolean isDoubanSort(MovieSort.SortData sortData) {
        return sortData != null && sortData.id != null && sortData.id.startsWith(PREFIX);
    }

    /** 构造顶栏标准解耦分类树（首页 + 电影/剧集/综艺/动漫/纪录片）。 */
    public static List<MovieSort.SortData> buildCategories(String homeTitle) {
        List<MovieSort.SortData> list = new ArrayList<>();
        list.add(new MovieSort.SortData("my0", TextUtils.isEmpty(homeTitle) ? "首页" : homeTitle));

        list.add(buildGroup("movie", "电影", new String[]{
                "热播推荐", "动作", "喜剧", "科幻", "悬疑", "爱情", "剧情", "犯罪", "恐怖", "惊悚", "战争"
        }));
        list.add(buildGroup("tv", "剧集", new String[]{
                "热播推荐", "国产剧", "欧美剧", "韩剧", "日剧", "泰剧", "港剧", "台剧", "海外剧", "悬疑", "古装"
        }));
        list.add(buildGroup("variety", "综艺", new String[]{
                "热播推荐", "真人秀", "脱口秀", "音乐", "访谈", "大陆", "港台", "日韩"
        }));
        list.add(buildGroup("anime", "动漫", new String[]{
                "热播推荐", "国产动漫", "日本动漫", "欧美动漫", "动画电影"
        }));
        list.add(buildGroup("doc", "纪录片", new String[]{
                "热播推荐", "历史", "自然", "人文", "美食", "科技", "犯罪"
        }));
        return list;
    }

    private static MovieSort.SortData buildGroup(String channel, String groupName, String[] subNames) {
        MovieSort.SortData group = new MovieSort.SortData(PREFIX + channel, groupName);
        group.filters = new ArrayList<>();
        group.children = new ArrayList<>();
        for (String sub : subNames) {
            MovieSort.SortData child = new MovieSort.SortData(PREFIX + channel + ":" + sub, sub);
            child.filters = new ArrayList<>();
            group.children.add(child);
        }
        return group;
    }

    /** 按页拉取豆瓣分类片库（page 从 1 开始，永不提前截断）。 */
    public static void fetchPage(Object tag, MovieSort.SortData sortData, int page, PageCallback callback) {
        if (!isDoubanSort(sortData) || page < 1) {
            callback.onError(false);
            return;
        }
        String[] parts = sortData.id.split(":", 3);
        final String channel = parts.length >= 2 ? parts[1] : "movie";
        final String sub = parts.length >= 3 ? parts[2] : "热播推荐";
        int start = (page - 1) * PAGE_SIZE;

        String url = buildRequestUrl(channel, sub, start);
        boolean useRexxar = start < REXXAR_LIMIT;
        String ua = useRexxar ? MOBILE_UA : UA.random();
        String referer = useRexxar ? "https://m.douban.com/movie/" : "https://movie.douban.com/";

        OkGo.<String>get(url)
                .tag(tag)
                .headers("User-Agent", ua)
                .headers("Referer", referer)
                .execute(new AbsCallback<String>() {
                    @Override
                    public String convertResponse(okhttp3.Response response) throws Throwable {
                        if (response.body() == null) {
                            throw new IllegalStateException("empty douban response");
                        }
                        return response.body().string();
                    }

                    @Override
                    public void onSuccess(Response<String> response) {
                        AbsXml parsed = parseResponse(response.body(), channel, sub, page);
                        callback.onSuccess(parsed);
                    }

                    @Override
                    public void onError(Response<String> response) {
                        super.onError(response);
                        Throwable ex = response.getException();
                        callback.onError(ex instanceof java.net.SocketTimeoutException);
                    }
                });
    }

    static String buildRequestUrl(String channel, String sub, int start) {
        String kind = resolveKind(channel, sub);
        String tags = resolveTags(channel, sub);
        if (start < REXXAR_LIMIT) {
            return "https://m.douban.com/rexxar/api/v2/" + kind + "/recommend?start=" + start
                    + "&count=" + PAGE_SIZE + "&sort=U&tags=" + encode(tags);
        }
        String searchTags = resolveSearchTags(channel, sub);
        return "https://movie.douban.com/j/new_search_subjects?sort=U&range=0,10&tags="
                + encode(searchTags) + "&start=" + start;
    }

    private static String resolveKind(String channel, String sub) {
        if ("movie".equals(channel)) return "movie";
        if ("anime".equals(channel) && "动画电影".equals(sub)) return "movie";
        return "tv";
    }

    private static String resolveTags(String channel, String sub) {
        boolean isHot = TextUtils.isEmpty(sub) || "热播推荐".equals(sub);
        switch (channel) {
            case "movie":
                return isHot ? "" : sub;
            case "tv":
                if (isHot) return "电视剧";
                if ("国产剧".equals(sub)) return "电视剧,中国大陆";
                if ("欧美剧".equals(sub)) return "电视剧,欧美";
                if ("韩剧".equals(sub)) return "电视剧,韩国";
                if ("日剧".equals(sub)) return "电视剧,日本";
                if ("泰剧".equals(sub)) return "电视剧,泰国";
                if ("港剧".equals(sub)) return "电视剧,中国香港";
                if ("台剧".equals(sub)) return "电视剧,中国台湾";
                if ("海外剧".equals(sub)) return "电视剧,海外";
                return "电视剧," + sub;
            case "variety":
                if (isHot) return "综艺";
                if ("大陆".equals(sub)) return "综艺,中国大陆";
                if ("港台".equals(sub)) return "综艺,中国香港";
                if ("日韩".equals(sub)) return "综艺,韩国";
                return "综艺," + sub;
            case "anime":
                if (isHot) return "动画";
                if ("国产动漫".equals(sub)) return "动画,中国大陆";
                if ("日本动漫".equals(sub)) return "动画,日本";
                if ("欧美动漫".equals(sub)) return "动画,美国";
                if ("动画电影".equals(sub)) return "动画";
                return "动画," + sub;
            case "doc":
                return isHot ? "纪录片" : ("纪录片," + sub);
            default:
                return isHot ? "" : sub;
        }
    }

    private static String resolveSearchTags(String channel, String sub) {
        boolean isHot = TextUtils.isEmpty(sub) || "热播推荐".equals(sub);
        switch (channel) {
            case "movie":
                return isHot ? "电影" : ("电影," + sub);
            case "tv":
                if (isHot) return "电视剧";
                if ("泰剧".equals(sub)) return "电视剧,泰国";
                if ("海外剧".equals(sub)) return "电视剧,海外";
                return "电视剧," + sub.replace("剧", "");
            case "variety":
                return isHot ? "综艺" : ("综艺," + sub);
            case "anime":
                return isHot ? "动漫" : ("动漫," + sub.replace("动漫", ""));
            case "doc":
                return isHot ? "纪录片" : ("纪录片," + sub);
            default:
                return "电影";
        }
    }

    static AbsXml parseResponse(String json, String channel, String sub, int page) {
        AbsXml absXml = new AbsXml();
        Movie movie = new Movie();
        movie.videoList = new ArrayList<>();
        movie.page = page;
        int rawCount = 0;
        try {
            JsonObject root = new Gson().fromJson(json, JsonObject.class);
            if (root != null && root.has("items") && root.get("items").isJsonArray()) {
                JsonArray items = root.getAsJsonArray("items");
                rawCount = items.size();
                for (JsonElement ele : items) {
                    if (!ele.isJsonObject()) continue;
                    JsonObject obj = ele.getAsJsonObject();
                    String title = str(obj, "title");
                    if (title.isEmpty()) continue;
                    String subtitle = str(obj, "card_subtitle");
                    if (shouldExclude(channel, sub, subtitle)) continue;
                    Movie.Video v = new Movie.Video();
                    v.name = title;
                    v.id = "msearch:" + title;
                    v.doubanId = str(obj, "id");
                    v.note = formatRating(obj);
                    String cover = "";
                    if (obj.has("pic") && obj.get("pic").isJsonObject()) {
                        JsonObject pic = obj.getAsJsonObject("pic");
                        cover = str(pic, "normal");
                        if (cover.isEmpty()) cover = str(pic, "large");
                    }
                    if (!cover.isEmpty()) {
                        v.pic = cover + "@User-Agent=" + UA.random() + "@Referer=https://www.douban.com/";
                    }
                    movie.videoList.add(v);
                }
            } else if (root != null && root.has("data") && root.get("data").isJsonArray()) {
                JsonArray data = root.getAsJsonArray("data");
                rawCount = data.size();
                for (JsonElement ele : data) {
                    if (!ele.isJsonObject()) continue;
                    JsonObject obj = ele.getAsJsonObject();
                    String title = str(obj, "title");
                    if (title.isEmpty()) continue;
                    Movie.Video v = new Movie.Video();
                    v.name = title;
                    v.id = "msearch:" + title;
                    v.doubanId = str(obj, "id");
                    v.note = str(obj, "rate");
                    String cover = str(obj, "cover");
                    if (!cover.isEmpty()) {
                        v.pic = cover + "@User-Agent=" + UA.random() + "@Referer=https://www.douban.com/";
                    }
                    movie.videoList.add(v);
                }
            }
        } catch (Throwable ignored) {
        }
        // 只要上游本次返回了数据，就允许继续无限翻页（不提前封死 maxPage）
        movie.pagecount = rawCount > 0 ? Math.max(page + 1, 999) : page;
        movie.recordcount = rawCount;
        absXml.movie = movie;
        return absXml;
    }

    private static boolean shouldExclude(String channel, String sub, String subtitle) {
        if (subtitle == null || subtitle.isEmpty()) return false;
        if ("movie".equals(channel)) {
            return subtitle.contains("动画") || subtitle.contains("动漫")
                    || subtitle.contains("综艺") || subtitle.contains("纪录片");
        }
        if ("tv".equals(channel)) {
            return subtitle.contains("动画") || subtitle.contains("动漫")
                    || subtitle.contains("综艺") || subtitle.contains("真人秀")
                    || subtitle.contains("脱口秀") || subtitle.contains("纪录片");
        }
        return false;
    }

    private static String formatRating(JsonObject obj) {
        try {
            if (obj.has("rating") && obj.get("rating").isJsonObject()) {
                JsonObject rating = obj.getAsJsonObject("rating");
                if (rating.has("value") && !rating.get("value").isJsonNull()) {
                    double v = rating.get("value").getAsDouble();
                    if (v > 0) return String.format(Locale.US, "%.1f", v);
                }
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    private static String str(JsonObject obj, String key) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) return "";
        try {
            return obj.get(key).getAsString().trim();
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String encode(String s) {
        if (s == null || s.isEmpty()) return "";
        try {
            return URLEncoder.encode(s, StandardCharsets.UTF_8.name());
        } catch (Throwable ignored) {
            return s;
        }
    }
}
