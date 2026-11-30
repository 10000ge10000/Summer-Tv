package com.github.tvbox.osc.util.media;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * 首片 SPS 真实画质解析器（PictureSizeParser + VideoQuality）单元测试：
 * 覆盖 H.264（含 frame_crop）、HEVC SPS、PNG 伪装垃圾头穿透、免 PAT/PMT TS 解复用、
 * AES-128 CBC 加密首片前段解密、MP4 stsd/avcC 以及异常损坏字节安全返回 UNKNOWN。
 */
public class PictureSizeParserTest {

    @Test
    public void parsesH264SpsInTsWithPngDisguiseAndFrameCrop() {
        // 构造真实 H.264 SPS：1920x1080（120x68 宏块 = 1920x1088，cropBottom=4 -> 1088 - 8 = 1080）
        byte[] sps1080 = buildH264SpsNal(1920, 1080);
        byte[] ts = wrapInTsWithPngGarbage(sps1080);
        VideoQuality q = PictureSizeParser.parse(ts);
        assertTrue(q.isKnown());
        assertEquals(1920, q.width);
        assertEquals(1080, q.height);
        assertEquals(VideoQuality.Codec.H264, q.codec);
        assertEquals(VideoQuality.Tier.FHD_1080P, q.tier);

        // 2.39:1 超宽银幕电影 1920x800 仍应归类为 1080P
        byte[] spsScope = buildH264SpsNal(1920, 800);
        VideoQuality qScope = PictureSizeParser.parse(wrapInTsWithPngGarbage(spsScope));
        assertEquals(1920, qScope.width);
        assertEquals(800, qScope.height);
        assertEquals(VideoQuality.Tier.FHD_1080P, qScope.tier);

        // 低清枪版 854x480 应识别为 SD_LOW
        byte[] sps480 = buildH264SpsNal(854, 480);
        VideoQuality q480 = PictureSizeParser.parse(wrapInTsWithPngGarbage(sps480));
        assertEquals(854, q480.width);
        assertEquals(480, q480.height);
        assertEquals(VideoQuality.Tier.SD_LOW, q480.tier);
        assertTrue(q480.isLowDefinition());
    }

    @Test
    public void parsesHevc4kSpsInTs() {
        byte[] hevc4k = buildHevcSpsNal(3840, 2160);
        byte[] ts = wrapInTsWithPngGarbage(hevc4k);
        VideoQuality q = PictureSizeParser.parse(ts);
        assertTrue(q.isKnown());
        assertEquals(3840, q.width);
        assertEquals(2160, q.height);
        assertEquals(VideoQuality.Codec.HEVC, q.codec);
        assertEquals(VideoQuality.Tier.UHD_4K, q.tier);
    }

    @Test
    public void decryptsAes128EncryptedSegmentHeadAndParsesSps() throws Exception {
        byte[] plainTs = wrapInTsWithPngGarbage(buildH264SpsNal(1920, 1080));
        // 对齐到 16 字节以便 AES/CBC/NoPadding 加密
        int paddedLen = ((plainTs.length + 15) / 16) * 16;
        byte[] padded = Arrays.copyOf(plainTs, paddedLen);

        byte[] key = "0123456789abcdef".getBytes("US-ASCII");
        byte[] iv = new byte[16];
        iv[15] = 7;

        Cipher enc = Cipher.getInstance("AES/CBC/NoPadding");
        enc.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        byte[] encrypted = enc.doFinal(padded);

        // 未解密前无法识别
        assertFalse(PictureSizeParser.parse(encrypted).isKnown());

        // clearHead 解密后准确识别 1920x1080
        byte[] cleared = PictureSizeParser.clearHead(encrypted, encrypted.length, key, iv);
        assertNotNull(cleared);
        VideoQuality q = PictureSizeParser.parse(cleared);
        assertEquals(1920, q.width);
        assertEquals(1080, q.height);
        assertEquals(VideoQuality.Tier.FHD_1080P, q.tier);
    }

    @Test
    public void parsesMp4StsdAvcCBox() {
        byte[] spsNal = buildH264SpsNal(1280, 720);
        // 去掉 Annex-B 起始码 00 00 00 01
        byte[] spsBody = Arrays.copyOfRange(spsNal, 4, spsNal.length);

        // avcC body: 6 bytes header + 2 bytes spsLen + spsBody
        ByteArrayOutputStream avcCBody = new ByteArrayOutputStream();
        avcCBody.write(1); // configurationVersion
        avcCBody.write(100); // profile
        avcCBody.write(0);
        avcCBody.write(31);
        avcCBody.write(0xFF);
        avcCBody.write(0xE1); // numSps = 1
        avcCBody.write((spsBody.length >>> 8) & 0xFF);
        avcCBody.write(spsBody.length & 0xFF);
        avcCBody.write(spsBody, 0, spsBody.length);
        byte[] avcCBox = mp4Box("avcC", avcCBody.toByteArray());

        // avc1 visual sample entry (78 bytes body + avcCBox)
        byte[] avc1Head = new byte[78];
        // offset 24..27 in body (= 32..35 from box start) -> 1280x720
        avc1Head[24] = (byte) (1280 >>> 8);
        avc1Head[25] = (byte) (1280 & 0xFF);
        avc1Head[26] = (byte) (720 >>> 8);
        avc1Head[27] = (byte) (720 & 0xFF);
        byte[] avc1Box = mp4Box("avc1", concat(avc1Head, avcCBox));

        byte[] stsdHead = new byte[]{0, 0, 0, 0, 0, 0, 0, 1};
        byte[] stsdBox = mp4Box("stsd", concat(stsdHead, avc1Box));
        byte[] moov = mp4Box("moov", mp4Box("trak", mp4Box("mdia", mp4Box("minf", mp4Box("stbl", stsdBox)))));
        byte[] ftyp = mp4Box("ftyp", new byte[]{'i', 's', 'o', 'm', 0, 0, 0, 0});
        byte[] mp4 = concat(ftyp, moov);

        VideoQuality q = PictureSizeParser.parse(mp4);
        assertTrue(q.isKnown());
        assertEquals(1280, q.width);
        assertEquals(720, q.height);
        assertEquals(VideoQuality.Tier.HD_720P, q.tier);
    }

    @Test
    public void corruptedOrEmptyBytesReturnUnknownSafely() {
        assertFalse(PictureSizeParser.parse(null).isKnown());
        assertFalse(PictureSizeParser.parse(new byte[0]).isKnown());
        assertFalse(PictureSizeParser.parse(new byte[]{1, 2, 3, 4, 5}).isKnown());
        byte[] noise = new byte[4096];
        Arrays.fill(noise, (byte) 0xAB);
        assertFalse(PictureSizeParser.parse(noise).isKnown());
    }

    // ==================== 构造标准 H.264 / HEVC SPS 与 TS/MP4 样本工具 ====================

    private static byte[] buildH264SpsNal(int width, int height) {
        int mbW = (width + 15) / 16;
        int mbH = (height + 15) / 16;
        int cropRight = (mbW * 16 - width) / 2;
        int cropBottom = (mbH * 16 - height) / 2;

        BitWriter bw = new BitWriter();
        bw.writeBits(100, 8); // High profile
        bw.writeBits(0, 8);   // constraint flags
        bw.writeBits(41, 8);  // level 4.1
        bw.writeUE(0);        // sps_id
        bw.writeUE(1);        // chroma_format_idc = 1 (4:2:0)
        bw.writeUE(0);        // bit_depth_luma_minus8
        bw.writeUE(0);        // bit_depth_chroma_minus8
        bw.writeBits(0, 1);   // qpprime_y_zero_transform_bypass
        bw.writeBits(0, 1);   // seq_scaling_matrix_present_flag
        bw.writeUE(0);        // log2_max_frame_num_minus4
        bw.writeUE(0);        // pic_order_cnt_type
        bw.writeUE(0);        // log2_max_pic_order_cnt_lsb_minus4
        bw.writeUE(2);        // max_num_ref_frames
        bw.writeBits(0, 1);   // gaps_in_frame_num_value_allowed_flag
        bw.writeUE(mbW - 1);
        bw.writeUE(mbH - 1);
        bw.writeBits(1, 1);   // frame_mbs_only_flag = 1
        bw.writeBits(1, 1);   // direct_8x8_inference_flag
        if (cropRight > 0 || cropBottom > 0) {
            bw.writeBits(1, 1);
            bw.writeUE(0);
            bw.writeUE(cropRight);
            bw.writeUE(0);
            bw.writeUE(cropBottom);
        } else {
            bw.writeBits(0, 1);
        }
        bw.writeBits(0, 1); // vui_parameters_present_flag

        byte[] rbsp = bw.toByteArray();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0); out.write(0); out.write(0); out.write(1);
        out.write(0x67); // H.264 SPS NAL header (type 7)
        out.write(rbsp, 0, rbsp.length);
        return out.toByteArray();
    }

    private static byte[] buildHevcSpsNal(int width, int height) {
        BitWriter bw = new BitWriter();
        bw.writeBits(0, 4); // vps_id
        bw.writeBits(0, 3); // max_sub_layers_minus1 = 0
        bw.writeBits(1, 1); // temporal_id_nesting_flag
        // profile_tier_level(1, 0): 96 bits
        for (int i = 0; i < 12; i++) bw.writeBits(0, 8);
        bw.writeUE(0);      // sps_id
        bw.writeUE(1);      // chroma_format_idc = 1
        bw.writeUE(width);
        bw.writeUE(height);
        bw.writeBits(0, 1); // conformance_window_flag = 0

        byte[] rbsp = bw.toByteArray();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0); out.write(0); out.write(0); out.write(1);
        out.write((33 << 1)); // HEVC SPS NAL header byte 0 (type 33)
        out.write(0x01);      // NAL header byte 1
        out.write(rbsp, 0, rbsp.length);
        return out.toByteArray();
    }

    private static byte[] wrapInTsWithPngGarbage(byte[] esNal) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        // 前置 64 字节 PNG 伪装垃圾头
        byte[] pngHeader = new byte[64];
        pngHeader[0] = (byte) 0x89; pngHeader[1] = 'P'; pngHeader[2] = 'N'; pngHeader[3] = 'G';
        out.write(pngHeader, 0, pngHeader.length);

        // 构造 3 个 188B TS 包（PID 0x100，第一个包带 PUSI + 视频 PES 00 00 01 E0）
        byte[] pes = new byte[9 + esNal.length];
        pes[0] = 0x00; pes[1] = 0x00; pes[2] = 0x01; pes[3] = (byte) 0xE0;
        pes[8] = 0; // pes_header_data_length
        System.arraycopy(esNal, 0, pes, 9, esNal.length);

        for (int pkt = 0; pkt < 3; pkt++) {
            byte[] ts = new byte[188];
            ts[0] = 0x47;
            ts[1] = (byte) ((pkt == 0 ? 0x40 : 0x00) | 0x01); // PUSI on pkt 0, PID=0x100
            ts[2] = 0x00;
            ts[3] = (byte) (0x10 | (pkt & 0x0F)); // payload only
            if (pkt == 0) {
                int copyLen = Math.min(pes.length, 184);
                System.arraycopy(pes, 0, ts, 4, copyLen);
            }
            out.write(ts, 0, ts.length);
        }
        return out.toByteArray();
    }

    private static byte[] mp4Box(String type, byte[] body) {
        int size = 8 + body.length;
        byte[] box = new byte[size];
        box[0] = (byte) (size >>> 24);
        box[1] = (byte) (size >>> 16);
        box[2] = (byte) (size >>> 8);
        box[3] = (byte) (size & 0xFF);
        for (int i = 0; i < 4; i++) box[4 + i] = (byte) type.charAt(i);
        System.arraycopy(body, 0, box, 8, body.length);
        return box;
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    private static final class BitWriter {
        private final ByteArrayOutputStream bos = new ByteArrayOutputStream();
        private int curByte = 0;
        private int bitCount = 0;

        void writeBits(int val, int n) {
            for (int i = n - 1; i >= 0; i--) {
                curByte = (curByte << 1) | ((val >>> i) & 1);
                bitCount++;
                if (bitCount == 8) {
                    bos.write(curByte);
                    curByte = 0;
                    bitCount = 0;
                }
            }
        }

        void writeUE(int val) {
            int codeNum = val + 1;
            int bits = 32 - Integer.numberOfLeadingZeros(codeNum);
            writeBits(0, bits - 1);
            writeBits(codeNum, bits);
        }

        byte[] toByteArray() {
            if (bitCount > 0) {
                bos.write(curByte << (8 - bitCount));
                curByte = 0;
                bitCount = 0;
            }
            return bos.toByteArray();
        }
    }
}
