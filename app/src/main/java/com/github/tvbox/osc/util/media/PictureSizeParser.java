package com.github.tvbox.osc.util.media;

import java.io.ByteArrayOutputStream;
import java.util.HashMap;
import java.util.Map;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * 首片视频真实宽高解析器（纯 Java，无 Android 依赖）。
 *
 * <p>支持：
 * <ol>
 *     <li>AES-128 CBC 前段内存解密（16 字节对齐，NoPadding）；</li>
 *     <li>MPEG-TS 伪装头穿透（前 2048B 搜索连续 3 次 188/192 步长 0x47 同步字节）+ 免 PAT/PMT 按 PID 聚拢视频 PES；</li>
 *     <li>H.264 / HEVC SPS Exp-Golomb 解码（含裁剪窗口 crop）；</li>
 *     <li>MP4 moov/trak/mdia/minf/stbl/stsd 与 avcC/hvcC 提取。</li>
 * </ol>
 */
public final class PictureSizeParser {

    private static final int MAX_SYNC_SEARCH = 2048;
    private static final int MAX_PID_BUFFER = 128 * 1024;
    private static final int MIN_DIM = 64;
    private static final int MAX_DIM = 16384;

    private PictureSizeParser() {
    }

    /** AES-128 CBC 前段内存解密，供加密首片解析 SPS。 */
    public static byte[] clearHead(byte[] raw, int len, byte[] key16, byte[] iv16) {
        if (raw == null || len < 16 || key16 == null || key16.length != 16 || iv16 == null || iv16.length != 16) {
            return null;
        }
        int aligned = (Math.min(len, raw.length) / 16) * 16;
        if (aligned < 16) return null;
        try {
            Cipher cipher = Cipher.getInstance("AES/CBC/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key16, "AES"), new IvParameterSpec(iv16));
            return cipher.doFinal(raw, 0, aligned);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static VideoQuality parse(byte[] data) {
        return data == null ? VideoQuality.UNKNOWN : parse(data, data.length);
    }

    /** 解析原始首片字节，提取真实画质；无法识别或数据不足时安全返回 {@link VideoQuality#UNKNOWN}。 */
    public static VideoQuality parse(byte[] data, int length) {
        if (data == null || length < 16) return VideoQuality.UNKNOWN;
        int len = Math.min(length, data.length);

        // 1. MP4 容器（ftyp / moov）
        if (looksLikeMp4(data, len)) {
            VideoQuality mp4 = parseMp4(data, len);
            if (mp4.isKnown()) return mp4;
        }

        // 2. MPEG-TS（含伪装 PNG/GIF 头穿透）
        VideoQuality ts = parseTs(data, len);
        if (ts.isKnown()) return ts;

        // 3. 兜底：原始 Annex-B 裸码流
        return parseAnnexB(data, 0, len);
    }

    // ==================== MPEG-TS 解复用 ====================

    private static VideoQuality parseTs(byte[] data, int len) {
        int[] strides = {188, 192};
        for (int stride : strides) {
            int syncOffset = findTsSync(data, len, stride);
            if (syncOffset < 0) continue;
            VideoQuality q = demuxTsForVideoSps(data, len, syncOffset, stride);
            if (q.isKnown()) return q;
        }
        return VideoQuality.UNKNOWN;
    }

    private static int findTsSync(byte[] data, int len, int stride) {
        int limit = Math.min(len - stride * 2 - 1, MAX_SYNC_SEARCH);
        for (int i = 0; i <= limit; i++) {
            int p0 = (stride == 192) ? i + 4 : i;
            if (p0 + stride * 2 >= len) break;
            if ((data[p0] & 0xFF) == 0x47
                    && (data[p0 + stride] & 0xFF) == 0x47
                    && (data[p0 + stride * 2] & 0xFF) == 0x47) {
                return p0;
            }
        }
        return -1;
    }

    private static VideoQuality demuxTsForVideoSps(byte[] data, int len, int firstSync, int stride) {
        Map<Integer, ByteArrayOutputStream> pidEs = new HashMap<>();
        Map<Integer, Boolean> pidIsVideo = new HashMap<>();

        for (int pos = firstSync; pos + 188 <= len; pos += stride) {
            if ((data[pos] & 0xFF) != 0x47) {
                // 允许极少数坏包后重新同步
                int resync = -1;
                int searchEnd = Math.min(len - 188, pos + stride * 2);
                for (int k = pos + 1; k <= searchEnd; k++) {
                    if ((data[k] & 0xFF) == 0x47 && (k + stride >= len || (data[k + stride] & 0xFF) == 0x47)) {
                        resync = k;
                        break;
                    }
                }
                if (resync < 0) break;
                pos = resync;
                if (pos + 188 > len) break;
            }

            int b1 = data[pos + 1] & 0xFF;
            int b2 = data[pos + 2] & 0xFF;
            int b3 = data[pos + 3] & 0xFF;

            boolean pusi = (b1 & 0x40) != 0;
            int pid = ((b1 & 0x1F) << 8) | b2;
            // 跳过 PAT/CAT/NIT/空包
            if (pid == 0 || pid == 1 || pid == 0x1FFF) continue;

            int afc = (b3 >>> 4) & 0x03;
            boolean hasPayload = (afc & 0x01) != 0;
            if (!hasPayload) continue;

            int payloadStart = pos + 4;
            if ((afc & 0x02) != 0) {
                int afLen = data[payloadStart] & 0xFF;
                payloadStart += 1 + afLen;
            }
            int packetEnd = pos + 188;
            if (payloadStart >= packetEnd) continue;

            int esStart = payloadStart;
            if (pusi) {
                if (payloadStart + 9 <= packetEnd
                        && data[payloadStart] == 0x00
                        && data[payloadStart + 1] == 0x00
                        && data[payloadStart + 2] == 0x01) {
                    int streamId = data[payloadStart + 3] & 0xFF;
                    if (streamId >= 0xE0 && streamId <= 0xEF) {
                        pidIsVideo.put(pid, Boolean.TRUE);
                        int pesHeaderDataLen = data[payloadStart + 8] & 0xFF;
                        esStart = payloadStart + 9 + pesHeaderDataLen;
                        if (esStart >= packetEnd) continue;
                    } else {
                        pidIsVideo.put(pid, Boolean.FALSE);
                        continue;
                    }
                }
            }

            if (!Boolean.TRUE.equals(pidIsVideo.get(pid))) continue;
            ByteArrayOutputStream bos = pidEs.get(pid);
            if (bos == null) {
                bos = new ByteArrayOutputStream(4096);
                pidEs.put(pid, bos);
            }
            int remaining = MAX_PID_BUFFER - bos.size();
            if (remaining <= 0) continue;
            int toWrite = Math.min(packetEnd - esStart, remaining);
            bos.write(data, esStart, toWrite);
        }

        for (ByteArrayOutputStream bos : pidEs.values()) {
            byte[] es = bos.toByteArray();
            VideoQuality q = parseAnnexB(es, 0, es.length);
            if (q.isKnown()) return q;
        }
        return VideoQuality.UNKNOWN;
    }

    // ==================== Annex-B NAL 扫描 ====================

    static VideoQuality parseAnnexB(byte[] buf, int offset, int len) {
        int end = Math.min(offset + len, buf.length);
        int i = offset;
        while (i + 4 < end) {
            int startCodeLen = matchStartCode(buf, i, end);
            if (startCodeLen == 0) {
                i++;
                continue;
            }
            int nalStart = i + startCodeLen;
            int next = findNextStartCode(buf, nalStart, end);
            int nalLen = next - nalStart;
            if (nalLen >= 4) {
                int header = buf[nalStart] & 0xFF;
                int h264Type = header & 0x1F;
                int hevcType = (header >>> 1) & 0x3F;

                // 优先尝试 H.264 SPS (forbidden_zero_bit == 0 && nal_unit_type == 7)
                if ((header & 0x80) == 0 && h264Type == 7) {
                    VideoQuality q = parseH264Sps(buf, nalStart + 1, nalLen - 1);
                    if (q.isKnown()) return q;
                }
                // 再尝试 HEVC SPS (forbidden_zero_bit == 0 && nal_unit_type == 33)
                if ((header & 0x80) == 0 && hevcType == 33 && nalLen >= 6) {
                    VideoQuality q = parseHevcSps(buf, nalStart + 2, nalLen - 2);
                    if (q.isKnown()) return q;
                }
            }
            i = next;
        }
        return VideoQuality.UNKNOWN;
    }

    private static int matchStartCode(byte[] buf, int pos, int end) {
        if (pos + 3 < end && buf[pos] == 0 && buf[pos + 1] == 0) {
            if (buf[pos + 2] == 1) return 3;
            if (pos + 4 < end && buf[pos + 2] == 0 && buf[pos + 3] == 1) return 4;
        }
        return 0;
    }

    private static int findNextStartCode(byte[] buf, int from, int end) {
        for (int i = from; i + 3 < end; i++) {
            if (buf[i] == 0 && buf[i + 1] == 0 && (buf[i + 2] == 1 || (buf[i + 2] == 0 && i + 3 < end && buf[i + 3] == 1))) {
                return i;
            }
        }
        return end;
    }

    // ==================== H.264 SPS 解码 ====================

    static VideoQuality parseH264Sps(byte[] raw, int offset, int len) {
        try {
            byte[] rbsp = removeEmulationPrevention(raw, offset, len);
            BitReader br = new BitReader(rbsp);
            int profileIdc = br.readBits(8);
            br.skipBits(8); // constraint_set_flags + reserved
            br.skipBits(8); // level_idc
            br.readUE();    // seq_parameter_set_id

            int chromaFormatIdc = 1;
            boolean separateColourPlane = false;
            if (isH264HighProfile(profileIdc)) {
                chromaFormatIdc = br.readUE();
                if (chromaFormatIdc == 3) {
                    separateColourPlane = br.readBit() == 1;
                }
                br.readUE(); // bit_depth_luma_minus8
                br.readUE(); // bit_depth_chroma_minus8
                br.skipBits(1); // qpprime_y_zero_transform_bypass_flag
                if (br.readBit() == 1) { // seq_scaling_matrix_present_flag
                    int count = (chromaFormatIdc != 3) ? 8 : 12;
                    for (int i = 0; i < count; i++) {
                        if (br.readBit() == 1) {
                            skipH264ScalingList(br, i < 6 ? 16 : 64);
                        }
                    }
                }
            }

            br.readUE(); // log2_max_frame_num_minus4
            int picOrderCntType = br.readUE();
            if (picOrderCntType == 0) {
                br.readUE(); // log2_max_pic_order_cnt_lsb_minus4
            } else if (picOrderCntType == 1) {
                br.skipBits(1); // delta_pic_order_always_zero_flag
                br.readSE();    // offset_for_non_ref_pic
                br.readSE();    // offset_for_top_to_bottom_field
                int numRef = br.readUE();
                if (numRef < 0 || numRef > 256) return VideoQuality.UNKNOWN;
                for (int i = 0; i < numRef; i++) {
                    br.readSE();
                }
            }

            br.readUE();    // max_num_ref_frames
            br.skipBits(1); // gaps_in_frame_num_value_allowed_flag

            int picWidthInMbsMinus1 = br.readUE();
            int picHeightInMapUnitsMinus1 = br.readUE();
            int frameMbsOnlyFlag = br.readBit();
            if (frameMbsOnlyFlag == 0) {
                br.skipBits(1); // mb_adaptive_frame_field_flag
            }
            br.skipBits(1); // direct_8x8_inference_flag

            int cropLeft = 0, cropRight = 0, cropTop = 0, cropBottom = 0;
            if (br.readBit() == 1) { // frame_cropping_flag
                cropLeft = br.readUE();
                cropRight = br.readUE();
                cropTop = br.readUE();
                cropBottom = br.readUE();
            }

            if (br.overflowed()) return VideoQuality.UNKNOWN;

            int width = (picWidthInMbsMinus1 + 1) * 16;
            int height = (2 - frameMbsOnlyFlag) * (picHeightInMapUnitsMinus1 + 1) * 16;

            int chromaArrayType = separateColourPlane ? 0 : chromaFormatIdc;
            int cropUnitX;
            int cropUnitY;
            if (chromaArrayType == 0) {
                cropUnitX = 1;
                cropUnitY = 2 - frameMbsOnlyFlag;
            } else {
                int subWidthC = (chromaFormatIdc == 1 || chromaFormatIdc == 2) ? 2 : 1;
                int subHeightC = (chromaFormatIdc == 1) ? 2 : 1;
                cropUnitX = subWidthC;
                cropUnitY = subHeightC * (2 - frameMbsOnlyFlag);
            }

            width -= (cropLeft + cropRight) * cropUnitX;
            height -= (cropTop + cropBottom) * cropUnitY;
            if (width < MIN_DIM || width > MAX_DIM || height < MIN_DIM || height > MAX_DIM) {
                return VideoQuality.UNKNOWN;
            }
            return VideoQuality.of(width, height, VideoQuality.Codec.H264);
        } catch (Throwable ignored) {
            return VideoQuality.UNKNOWN;
        }
    }

    private static boolean isH264HighProfile(int p) {
        return p == 100 || p == 110 || p == 122 || p == 244 || p == 44
                || p == 83 || p == 86 || p == 118 || p == 128
                || p == 138 || p == 139 || p == 134 || p == 135;
    }

    private static void skipH264ScalingList(BitReader br, int size) {
        int lastScale = 8;
        int nextScale = 8;
        for (int j = 0; j < size; j++) {
            if (nextScale != 0) {
                int deltaScale = br.readSE();
                nextScale = (lastScale + deltaScale + 256) % 256;
            }
            lastScale = (nextScale == 0) ? lastScale : nextScale;
        }
    }

    // ==================== HEVC SPS 解码 ====================

    static VideoQuality parseHevcSps(byte[] raw, int offset, int len) {
        try {
            byte[] rbsp = removeEmulationPrevention(raw, offset, len);
            BitReader br = new BitReader(rbsp);
            br.skipBits(4); // sps_video_parameter_set_id
            int maxSubLayersMinus1 = br.readBits(3);
            br.skipBits(1); // sps_temporal_id_nesting_flag

            // profile_tier_level(1, maxSubLayersMinus1)
            br.skipBits(96); // general_profile_space..general_level_idc (12 bytes)
            boolean[] subLayerProfilePresent = new boolean[maxSubLayersMinus1];
            boolean[] subLayerLevelPresent = new boolean[maxSubLayersMinus1];
            for (int i = 0; i < maxSubLayersMinus1; i++) {
                subLayerProfilePresent[i] = br.readBit() == 1;
                subLayerLevelPresent[i] = br.readBit() == 1;
            }
            if (maxSubLayersMinus1 > 0) {
                for (int i = maxSubLayersMinus1; i < 8; i++) {
                    br.skipBits(2);
                }
            }
            for (int i = 0; i < maxSubLayersMinus1; i++) {
                if (subLayerProfilePresent[i]) br.skipBits(88);
                if (subLayerLevelPresent[i]) br.skipBits(8);
            }

            br.readUE(); // sps_seq_parameter_set_id
            int chromaFormatIdc = br.readUE();
            if (chromaFormatIdc == 3) {
                br.skipBits(1); // separate_colour_plane_flag
            }
            int width = br.readUE();
            int height = br.readUE();

            if (br.readBit() == 1) { // conformance_window_flag
                int confLeft = br.readUE();
                int confRight = br.readUE();
                int confTop = br.readUE();
                int confBottom = br.readUE();
                int subWidthC = (chromaFormatIdc == 1 || chromaFormatIdc == 2) ? 2 : 1;
                int subHeightC = (chromaFormatIdc == 1) ? 2 : 1;
                width -= subWidthC * (confLeft + confRight);
                height -= subHeightC * (confTop + confBottom);
            }

            if (br.overflowed()) return VideoQuality.UNKNOWN;
            if (width < MIN_DIM || width > MAX_DIM || height < MIN_DIM || height > MAX_DIM) {
                return VideoQuality.UNKNOWN;
            }
            return VideoQuality.of(width, height, VideoQuality.Codec.HEVC);
        } catch (Throwable ignored) {
            return VideoQuality.UNKNOWN;
        }
    }

    // ==================== MP4 stsd / avcC / hvcC 解析 ====================

    private static boolean looksLikeMp4(byte[] data, int len) {
        if (len < 12) return false;
        String t = boxType(data, 4);
        return "ftyp".equals(t) || "moov".equals(t) || "wide".equals(t) || "free".equals(t) || "mdat".equals(t);
    }

    private static VideoQuality parseMp4(byte[] data, int len) {
        return scanMp4Boxes(data, 0, len, 0);
    }

    private static VideoQuality scanMp4Boxes(byte[] data, int start, int end, int depth) {
        if (depth > 8) return VideoQuality.UNKNOWN;
        int pos = start;
        while (pos + 8 <= end) {
            long size = readU32(data, pos);
            String type = boxType(data, pos + 4);
            int headerSize = 8;
            if (size == 1 && pos + 16 <= end) {
                size = readU64(data, pos + 8);
                headerSize = 16;
            } else if (size == 0) {
                size = end - pos;
            }
            if (size < headerSize || pos + size > end) {
                // 若 moov 被探测窗口截断，仍尝试在已读入窗口内向里扫描
                if ("moov".equals(type) || "trak".equals(type) || "mdia".equals(type)
                        || "minf".equals(type) || "stbl".equals(type)) {
                    VideoQuality partial = scanMp4Boxes(data, pos + headerSize, end, depth + 1);
                    if (partial.isKnown()) return partial;
                }
                break;
            }
            int boxEnd = (int) (pos + size);
            int bodyStart = pos + headerSize;

            if ("moov".equals(type) || "trak".equals(type) || "mdia".equals(type)
                    || "minf".equals(type) || "stbl".equals(type)) {
                VideoQuality inner = scanMp4Boxes(data, bodyStart, boxEnd, depth + 1);
                if (inner.isKnown()) return inner;
            } else if ("stsd".equals(type)) {
                VideoQuality q = parseStsd(data, bodyStart, boxEnd);
                if (q.isKnown()) return q;
            }
            pos = boxEnd;
        }
        return VideoQuality.UNKNOWN;
    }

    private static VideoQuality parseStsd(byte[] data, int start, int end) {
        // FullBox: version(1) + flags(3) + entry_count(4) = 8 bytes
        if (start + 8 > end) return VideoQuality.UNKNOWN;
        long entryCount = readU32(data, start + 4);
        int pos = start + 8;
        for (long i = 0; i < entryCount && pos + 8 <= end; i++) {
            long size = readU32(data, pos);
            String type = boxType(data, pos + 4);
            if (size < 8 || pos + size > end) break;
            int entryEnd = (int) (pos + size);

            boolean isAvc = "avc1".equals(type) || "avc3".equals(type);
            boolean isHevc = "hvc1".equals(type) || "hev1".equals(type);
            if (isAvc || isHevc) {
                // VisualSampleEntry 固定 86 字节（含 8 字节 box header）
                // width 在 offset 32 (2B)，height 在 offset 34 (2B)
                int fallbackW = 0;
                int fallbackH = 0;
                if (pos + 36 <= entryEnd) {
                    fallbackW = readU16(data, pos + 32);
                    fallbackH = readU16(data, pos + 34);
                }
                if (pos + 86 <= entryEnd) {
                    VideoQuality fromConfig = parseVisualSampleChildren(data, pos + 86, entryEnd);
                    if (fromConfig.isKnown()) return fromConfig;
                }
                VideoQuality fallback = VideoQuality.of(fallbackW, fallbackH,
                        isAvc ? VideoQuality.Codec.H264 : VideoQuality.Codec.HEVC);
                if (fallback.isKnown()) return fallback;
            }
            pos = entryEnd;
        }
        return VideoQuality.UNKNOWN;
    }

    private static VideoQuality parseVisualSampleChildren(byte[] data, int start, int end) {
        int pos = start;
        while (pos + 8 <= end) {
            long size = readU32(data, pos);
            String type = boxType(data, pos + 4);
            if (size < 8 || pos + size > end) break;
            int boxEnd = (int) (pos + size);
            if ("avcC".equals(type)) {
                VideoQuality q = parseAvcC(data, pos + 8, boxEnd);
                if (q.isKnown()) return q;
            } else if ("hvcC".equals(type)) {
                VideoQuality q = parseHvcC(data, pos + 8, boxEnd);
                if (q.isKnown()) return q;
            }
            pos = boxEnd;
        }
        return VideoQuality.UNKNOWN;
    }

    private static VideoQuality parseAvcC(byte[] data, int start, int end) {
        // AVCDecoderConfigurationRecord: 6 bytes header, numOfSps = byte[5] & 0x1F
        if (start + 8 > end) return VideoQuality.UNKNOWN;
        int numSps = data[start + 5] & 0x1F;
        int pos = start + 6;
        for (int i = 0; i < numSps && pos + 2 <= end; i++) {
            int spsLen = readU16(data, pos);
            pos += 2;
            if (spsLen < 2 || pos + spsLen > end) break;
            // sps[0] 是 NAL header (0x67)
            VideoQuality q = parseH264Sps(data, pos + 1, spsLen - 1);
            if (q.isKnown()) return q;
            pos += spsLen;
        }
        return VideoQuality.UNKNOWN;
    }

    private static VideoQuality parseHvcC(byte[] data, int start, int end) {
        // HEVCDecoderConfigurationRecord: 22 bytes header + numOfArrays(1)
        if (start + 23 > end) return VideoQuality.UNKNOWN;
        int numArrays = data[start + 22] & 0xFF;
        int pos = start + 23;
        for (int i = 0; i < numArrays && pos + 3 <= end; i++) {
            int nalType = data[pos] & 0x3F;
            int numNalus = readU16(data, pos + 1);
            pos += 3;
            for (int j = 0; j < numNalus && pos + 2 <= end; j++) {
                int nalLen = readU16(data, pos);
                pos += 2;
                if (nalLen < 2 || pos + nalLen > end) return VideoQuality.UNKNOWN;
                if (nalType == 33 && nalLen >= 4) {
                    VideoQuality q = parseHevcSps(data, pos + 2, nalLen - 2);
                    if (q.isKnown()) return q;
                }
                pos += nalLen;
            }
        }
        return VideoQuality.UNKNOWN;
    }

    // ==================== RBSP & Exp-Golomb 位流读取 ====================

    static byte[] removeEmulationPrevention(byte[] data, int offset, int len) {
        byte[] out = new byte[len];
        int outLen = 0;
        int zeroCount = 0;
        int end = Math.min(offset + len, data.length);
        for (int i = offset; i < end; i++) {
            byte b = data[i];
            if (zeroCount == 2 && b == 0x03) {
                zeroCount = 0;
                continue;
            }
            out[outLen++] = b;
            if (b == 0x00) {
                zeroCount++;
            } else {
                zeroCount = 0;
            }
        }
        if (outLen == out.length) return out;
        byte[] trimmed = new byte[outLen];
        System.arraycopy(out, 0, trimmed, 0, outLen);
        return trimmed;
    }

    private static final class BitReader {
        private final byte[] data;
        private int bitPos = 0;
        private boolean overflow = false;

        BitReader(byte[] data) {
            this.data = data;
        }

        boolean overflowed() {
            return overflow;
        }

        int readBit() {
            if (bitPos >= data.length * 8) {
                overflow = true;
                return 0;
            }
            int byteIdx = bitPos >>> 3;
            int shift = 7 - (bitPos & 7);
            bitPos++;
            return (data[byteIdx] >>> shift) & 1;
        }

        int readBits(int n) {
            int val = 0;
            for (int i = 0; i < n; i++) {
                val = (val << 1) | readBit();
            }
            return val;
        }

        void skipBits(int n) {
            bitPos += n;
            if (bitPos > data.length * 8) {
                overflow = true;
            }
        }

        int readUE() {
            int leadingZeros = 0;
            while (!overflow && readBit() == 0) {
                leadingZeros++;
                if (leadingZeros > 30) {
                    overflow = true;
                    return 0;
                }
            }
            if (leadingZeros == 0) return 0;
            int suffix = readBits(leadingZeros);
            return ((1 << leadingZeros) - 1) + suffix;
        }

        int readSE() {
            int codeNum = readUE();
            int sign = ((codeNum & 1) == 1) ? 1 : -1;
            return sign * ((codeNum + 1) >>> 1);
        }
    }

    private static int readU16(byte[] b, int off) {
        return ((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF);
    }

    private static long readU32(byte[] b, int off) {
        return ((long) (b[off] & 0xFF) << 24)
                | ((long) (b[off + 1] & 0xFF) << 16)
                | ((long) (b[off + 2] & 0xFF) << 8)
                | (b[off + 3] & 0xFF);
    }

    private static long readU64(byte[] b, int off) {
        return (readU32(b, off) << 32) | readU32(b, off + 4);
    }

    private static String boxType(byte[] b, int off) {
        return new String(new char[]{
                (char) (b[off] & 0xFF),
                (char) (b[off + 1] & 0xFF),
                (char) (b[off + 2] & 0xFF),
                (char) (b[off + 3] & 0xFF)
        });
    }
}
