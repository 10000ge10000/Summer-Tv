package com.github.tvbox.osc.util;

import java.util.ArrayDeque;

/** 单集的缓冲事件按单调时钟计时，重复状态回调不会重置同一次缓冲。 */
public final class BufferWindow {
    private final ArrayDeque<Long> recent = new ArrayDeque<>();
    private long start = -1;
    private boolean counted;
    private boolean checked;
    private long muteUntil;

    public void start(long now) {
        if (start < 0) start = now;
    }

    public void end(long now) {
        if (start >= 0) check(now);
        start = -1;
        counted = checked = false;
    }

    public void reset() {
        start = -1;
        counted = checked = false;
        recent.clear();
        muteUntil = 0;
    }

    public void dismiss(long now) {
        muteUntil = now + 60000;
        recent.clear();
    }

    public boolean check(long now) {
        if (start < 0 || checked || now - start < 2000) return false;
        while (!recent.isEmpty() && now - recent.peekFirst() > 60000) recent.removeFirst();
        if (!counted) {
            recent.addLast(start + 2000);
            counted = true;
        }
        if (now - start < 8000 && recent.size() < 3) return false;
        checked = true;
        return now >= muteUntil;
    }
}
