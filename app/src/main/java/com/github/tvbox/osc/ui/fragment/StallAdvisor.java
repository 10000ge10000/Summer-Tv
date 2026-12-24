package com.github.tvbox.osc.ui.fragment;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.os.Handler;
import android.os.SystemClock;
import android.view.View;
import android.widget.TextView;

import com.github.tvbox.osc.R;
import com.github.tvbox.osc.bean.Movie;
import com.github.tvbox.osc.bean.VodInfo;
import com.github.tvbox.osc.player.MyVideoView;
import com.github.tvbox.osc.util.BufferWindow;
import com.github.tvbox.osc.util.EpisodeMatcher;
import com.github.tvbox.osc.util.PlaybackCandidates;
import com.github.tvbox.osc.util.SourceFetcher;
import com.github.tvbox.osc.util.StreamProbe;
import com.github.tvbox.osc.util.WorkExclusionStore;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import xyz.doikki.videoplayer.player.VideoView;

/** 每次缓冲只做一次有上限的候选检查，用户确认之前不改变播放状态。 */
final class StallAdvisor {
    interface Switch {
        void accept(VodInfo info, String flag, int index);
    }

    private final MyVideoView player;
    private final View panel;
    private final Switch callback;
    private final Handler handler = new Handler(android.os.Looper.getMainLooper());
    private final BufferWindow window = new BufferWindow();
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private AtomicBoolean token;
    private long seekAt;
    private long since;

    StallAdvisor(MyVideoView player, View panel, Switch callback) {
        this.player = player;
        this.panel = panel;
        this.callback = callback;
        panel.findViewById(R.id.noticeTitle).setVisibility(View.GONE);
        ((TextView) panel.findViewById(R.id.noticeMessage)).setText(R.string.vod_better_line);
        ((TextView) panel.findViewById(R.id.noticeAccept)).setText(R.string.vod_change_line);
        TextView stay = panel.findViewById(R.id.noticeOther);
        stay.setText(R.string.vod_keep_line);
        stay.setOnClickListener(v -> decline());
    }

    boolean visible() { return panel.getVisibility() == View.VISIBLE; }

    void decline() {
        window.dismiss(SystemClock.elapsedRealtime());
        hide();
    }

    private void hide() {
        panel.setVisibility(View.GONE);
        panel.findViewById(R.id.noticeAccept).setOnClickListener(null);
    }

    void end() {
        if (token != null) {
            token.set(true);
            token = null;
            if (com.github.tvbox.osc.BuildConfig.DEBUG)
                android.util.Log.d("SummerPlayback", "bufferMs=" + (SystemClock.elapsedRealtime() - since));
            if (seekAt == player.getLastSeekMs()) window.end(SystemClock.elapsedRealtime());
            else window.reset();
        }
        handler.removeCallbacksAndMessages(null);
        hide();
    }

    void reset() { end(); window.reset(); }
    void release() { reset(); worker.shutdownNow(); }

    private boolean online() {
        ConnectivityManager cm = (ConnectivityManager) player.getContext().getSystemService(Context.CONNECTIVITY_SERVICE);
        NetworkInfo info = cm == null ? null : cm.getActiveNetworkInfo();
        return info != null && info.isConnected();
    }

    private boolean valid(AtomicBoolean attempt) {
        return token == attempt && !attempt.get() && player.getLastSeekMs() == seekAt
                && player.getCurrentPlayState() == VideoView.STATE_BUFFERING && online();
    }

    void begin(VodInfo current, List<PlaybackCandidates.Candidate> candidates) {
        if (token != null || current == null || current.seriesMap == null || !online()) return;
        since = SystemClock.elapsedRealtime();
        seekAt = player.getLastSeekMs();
        if (seekAt >= 0 && since - seekAt < 1500) return;
        window.start(since);
        final AtomicBoolean attempt = new AtomicBoolean();
        token = attempt;
        Runnable check = () -> {
            if (!valid(attempt) || !window.check(SystemClock.elapsedRealtime())) return;
            String flag = current.playFlag;
            int index = current.getplayIndex();
            ArrayList<PlaybackCandidates.Candidate> sites = new ArrayList<>(candidates);
            worker.execute(() -> {
                try {
                    if (probe(current, flag, index, current, attempt)) return;
                    int checked = 0;
                    for (PlaybackCandidates.Candidate site : sites) {
                        if (attempt.get() || checked++ >= 3) return;
                        if (site.sourceKey.equals(current.sourceKey)
                                || WorkExclusionStore.isExcluded(current.name, site.sourceKey, site.id)) continue;
                        Movie.Video item = new Movie.Video();
                        item.sourceKey = site.sourceKey;
                        item.id = site.id;
                        item.name = site.name;
                        VodInfo other = SourceFetcher.ensureDetail(item, attempt);
                        if (other != null && probe(current, flag, index, other, attempt)) return;
                    }
                } catch (RuntimeException ignored) {
                    // 探测失败不能打断原线路。
                }
            });
        };
        handler.postDelayed(check, 2000);
        handler.postDelayed(check, 8000);
    }

    private boolean probe(VodInfo current, String currentFlag, int currentIndex, VodInfo target,
                          AtomicBoolean attempt) {
        if (target.seriesMap == null || target.seriesFlags == null) return false;
        List<VodInfo.VodSeries> from = current.seriesMap.get(currentFlag);
        if (from == null || currentIndex < 0 || currentIndex >= from.size()) return false;
        int checked = 0;
        for (VodInfo.VodSeriesFlag f : target.seriesFlags) {
            if (attempt.get() || checked >= 3) return false;
            if (target == current && f.name.equals(currentFlag)) continue;
            List<VodInfo.VodSeries> to = target.seriesMap.get(f.name);
            if (to == null) continue;
            int index = EpisodeMatcher.verifiedEpisode(current.name, names(from), target.name, names(to), currentIndex);
            if (index < 0) continue;
            String url = to.get(index).url;
            if (url == null || url.equals(from.get(currentIndex).url) || !StreamProbe.isDirectStreamUrl(url)) continue;
            checked++;
            StreamProbe.Result test = StreamProbe.probeFresh(url, target.sourceKey, attempt);
            if (com.github.tvbox.osc.BuildConfig.DEBUG)
                android.util.Log.d("SummerPlayback", "probe=" + test.status + " elapsedMs=" + test.latencyMs);
            if (!test.isPlayable() || test.latencyMs > 2000 || attempt.get()) continue;
            handler.post(() -> {
                if (!valid(attempt) || current.getplayIndex() != currentIndex
                        || !currentFlag.equals(current.playFlag)) return;
                panel.setVisibility(View.VISIBLE);
                View accept = panel.findViewById(R.id.noticeAccept);
                accept.setOnClickListener(v -> {
                    if (!valid(attempt)) { end(); return; }
                    end();
                    callback.accept(target, f.name, index);
                });
                accept.requestFocusFromTouch();
            });
            return true;
        }
        return false;
    }

    private static List<String> names(List<VodInfo.VodSeries> series) {
        List<String> result = new ArrayList<>(series.size());
        for (VodInfo.VodSeries s : series) result.add(s.name);
        return result;
    }
}
