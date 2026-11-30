package com.github.tvbox.osc.util.media;

/**
 * 首片实测视频画质信息（纯 Java，无 Android 依赖）。
 *
 * <p>兼容 2.39:1 等超宽银幕电影：同时考察长边与短边，避免 1920x800 被误判为 720P。
 */
public final class VideoQuality {

    public enum Codec {
        H264,
        HEVC,
        UNKNOWN
    }

    public enum Tier {
        UHD_4K(4, "4K"),
        FHD_1080P(3, "1080P"),
        HD_720P(2, "720P"),
        UNKNOWN(1, ""),
        SD_LOW(0, "标清");

        public final int rank;
        public final String label;

        Tier(int rank, String label) {
            this.rank = rank;
            this.label = label;
        }
    }

    public static final VideoQuality UNKNOWN = new VideoQuality(0, 0, Codec.UNKNOWN, Tier.UNKNOWN);

    public final int width;
    public final int height;
    public final Codec codec;
    public final Tier tier;

    public VideoQuality(int width, int height, Codec codec, Tier tier) {
        this.width = width;
        this.height = height;
        this.codec = codec == null ? Codec.UNKNOWN : codec;
        this.tier = tier == null ? Tier.UNKNOWN : tier;
    }

    public static VideoQuality of(int width, int height, Codec codec) {
        if (width < 64 || width > 16384 || height < 64 || height > 16384) {
            return UNKNOWN;
        }
        return new VideoQuality(width, height, codec, classify(width, height));
    }

    public static Tier classify(int width, int height) {
        if (width < 64 || width > 16384 || height < 64 || height > 16384) {
            return Tier.UNKNOWN;
        }
        int longEdge = Math.max(width, height);
        int shortEdge = Math.min(width, height);
        if (longEdge >= 3600 || shortEdge >= 2000) {
            return Tier.UHD_4K;
        }
        if (longEdge >= 1800 || shortEdge >= 1000) {
            return Tier.FHD_1080P;
        }
        if (longEdge >= 1200 || shortEdge >= 680) {
            return Tier.HD_720P;
        }
        return Tier.SD_LOW;
    }

    public boolean isKnown() {
        return width > 0 && height > 0 && tier != Tier.UNKNOWN;
    }

    public boolean isHighDefinition() {
        return tier == Tier.UHD_4K || tier == Tier.FHD_1080P || tier == Tier.HD_720P;
    }

    public boolean isLowDefinition() {
        return tier == Tier.SD_LOW;
    }

    public String label() {
        return tier.label;
    }

    @Override
    public String toString() {
        if (!isKnown()) return "UNKNOWN";
        return width + "x" + height + "(" + codec + "," + tier.label + ")";
    }
}
