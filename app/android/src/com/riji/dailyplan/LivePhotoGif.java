package com.riji.dailyplan;

import android.graphics.Bitmap;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.util.Base64;
import android.util.Log;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;

/**
 * 把小米/安卓「动态照片（实况照片）」抽成一张循环 GIF。
 *
 * 动态照片本质是一个 JPEG 文件、尾部拼了一段 MP4 短视频，靠 XMP 元数据标记位置。
 * WebView 的 &lt;img&gt; 只认 JPEG 封面，尾部的 MP4 会被忽略，所以显示成静态图。
 * 这里在原生层把 MP4 抽出来、解码抽帧、编码成 GIF，交回前端就能「动」。
 *
 * 支持两种元数据格式：
 *  1. 旧版小米 MicroVideo：XMP 里 GCamera:MicroVideoOffset = 视频部分字节大小
 *  2. 新版 Google Motion Photo v1：XMP 里 Container:Directory 最后一项 Item:Semantic=MotionPhoto 的 Item:Length
 */
public final class LivePhotoGif {

    private static final String TAG = "LivePhotoGif";

    // 抽帧数 / GIF 尺寸：太大会卡、太小看不清，折中取 12 帧、最长边 360
    private static final int FRAME_COUNT = 12;
    private static final int MAX_SIDE = 360;
    private static final int DELAY_CS = 12; // 每帧 120ms，近似原视频 ~12fps 的回放节奏

    private LivePhotoGif() {}

    /** 最后一次转换的失败原因（供 MainActivity 用 Toast 反馈给用户，便于真机定位） */
    public static volatile String lastError = "";

    private static void fail(String why) {
        lastError = why;
        Log.w(TAG, why);
    }

    /** 处理一个动态照片的完整流程，成功返回 GIF 的 base64（data:image/gif;base64, 前缀不在这里加），失败返回 null */
    public static String convertToGifBase64(byte[] data) {
        lastError = "";
        try {
            if (data == null || data.length < 64) { fail("数据为空/过小(" + (data == null ? 0 : data.length) + "B)"); return null; }

            long[] mp4 = locateMp4(data);
            if (mp4 == null) { fail("未找到尾部 MP4(ftyp)，文件可能非动态照片或被重编码"); return null; }
            int off = (int) mp4[0];
            int len = (int) mp4[1];
            if (off < 0 || len <= 0 || off + len > data.length) { fail("MP4 定位越界 off=" + off + " len=" + len + " total=" + data.length); return null; }

            // 校验尾部确实是 MP4（ftyp box）
            if (!startsWithFtyp(data, off)) { fail("定位处非 ftyp 头"); return null; }

            byte[] mp4Bytes = new byte[len];
            System.arraycopy(data, off, mp4Bytes, 0, len);
            Log.i(TAG, "找到 MP4: off=" + off + " len=" + len + " 文件总长=" + data.length);

            Bitmap[] frames = decodeFrames(mp4Bytes);
            if (frames == null || frames.length < 2) { fail("解码抽帧失败，见 Log"); return null; }

            byte[] gif = encodeGif(frames, DELAY_CS);
            if (gif == null) { fail("GIF 编码失败"); return null; }
            lastError = "";
            return Base64.encodeToString(gif, Base64.NO_WRAP);
        } catch (Throwable t) {
            fail("异常: " + t.getClass().getSimpleName() + " " + t.getMessage());
            Log.w(TAG, "convert fail", t);
            return null;
        }
    }

    /** 返回 [offset, length]，定位文件尾部 MP4 的位置；找不到返回 null */
    private static long[] locateMp4(byte[] d) {
        // 主路径：直接扫描 ftyp box（MP4 头）位置，取到文件尾。这是最可靠的定位方式——
        // 动态照片的 MP4 一定以 ftyp 开头，且紧跟 JPEG 尾部；XMP 里的 Item:Length 因
        // 各家（小米 GainMap / OPPO OpCamera）属性顺序、字段命名不一，容易解析错，
        // 只作为交叉验证，不再作为唯一依据。
        int f = findFtyp(d);
        if (f > 0 && f < d.length - 8) {
            return new long[]{f, d.length - f};
        }

        // 找不到 ftyp 时，退回 XMP 元数据定位（旧版 MicroVideo / 新版 Motion Photo Length）
        String xmp = extractXmp(d);
        if (xmp != null && xmp.length() > 0) {
            long mpLen = parseMotionPhotoLength(xmp);
            if (mpLen > 0 && mpLen < d.length && startsWithFtyp(d, d.length - (int) mpLen)) {
                return new long[]{d.length - mpLen, mpLen};
            }
            long mv = parseMicroVideoOffset(xmp);
            if (mv > 0 && mv < d.length && startsWithFtyp(d, d.length - (int) mv)) {
                return new long[]{d.length - mv, mv};
            }
        }
        return null;
    }

    /** 从 JPEG 里抽出 XMP（APP1 段，标识 http://ns.adobe.com/xap/1.0/） */
    private static String extractXmp(byte[] d) {
        try {
            if (d.length < 4 || (d[0] & 0xFF) != 0xFF || (d[1] & 0xFF) != 0xD8) return null;
            int p = 2;
            while (p + 4 <= d.length) {
                if ((d[p] & 0xFF) != 0xFF) break;
                int marker = d[p + 1] & 0xFF;
                if (marker == 0xDA || marker == 0xD9) break; // SOS / EOI，之后的段不是元数据
                int segLen = ((d[p + 2] & 0xFF) << 8) | (d[p + 3] & 0xFF);
                if (segLen < 2) break;
                if (marker == 0xE1) { // APP1
                    int hdrStart = p + 4;
                    int hdrLen = Math.min(segLen - 2, 64);
                    String hdr = new String(d, hdrStart, hdrLen, "ISO-8859-1");
                    if (hdr.indexOf("http://ns.adobe.com/xap/1.0/") >= 0) {
                        int contentStart = hdrStart + "http://ns.adobe.com/xap/1.0/".length() + 1;
                        int contentLen = segLen - 2 - ("http://ns.adobe.com/xap/1.0/".length() + 1);
                        if (contentLen > 0) {
                            return new String(d, contentStart, contentLen, "UTF-8");
                        }
                    }
                }
                p += 2 + segLen;
            }
        } catch (Throwable t) { Log.w(TAG, "extractXmp", t); }
        return null;
    }

    private static long parseMotionPhotoLength(String xmp) {
        // 找 MotionPhoto 那一项里声明的 Item:Length。结构形如
        // <Container:Item Item:Mime="video/mp4" Item:Semantic="MotionPhoto" Item:Length="4775207"/>
        // 注意：Item:Length 在 Item:Semantic 之后（属性顺序 Mime→Semantic→Length），
        // 必须往后找；往回找会误拿到 Primary/GainMap 的 Length，导致 MP4 定位错误。
        long last = -1;
        int idx = xmp.indexOf("Item:Semantic=\"MotionPhoto\"");
        if (idx < 0) idx = xmp.indexOf("Item:Semantic='MotionPhoto'");
        if (idx >= 0) {
            // 先定位这个 Item 的结束（下一个 Container:Item 或 rdf:li 的收尾），避免越界拿到下一项
            int end = xmp.length();
            int nxt = xmp.indexOf("Container:Item", idx + 1);
            if (nxt >= 0 && nxt < end) end = nxt;
            // 往后找第一个 Item:Length
            int li = xmp.indexOf("Item:Length=\"", idx);
            if (li >= 0 && li >= end) li = -1;
            if (li < 0) {
                int li2 = xmp.indexOf("Item:Length='", idx);
                if (li2 >= 0 && li2 < end) li = li2;
            }
            if (li >= 0 && li < end) {
                int eq = xmp.indexOf('=', li);
                int q1 = xmp.indexOf('"', eq + 1);
                if (q1 < 0 || q1 >= end) { // 单引号写法
                    q1 = xmp.indexOf('\'', eq + 1);
                    if (q1 < 0 || q1 >= end) q1 = -1;
                }
                if (q1 >= 0) {
                    char quote = xmp.charAt(q1);
                    int q2 = xmp.indexOf(quote, q1 + 1);
                    if (q2 > q1 && q2 < end) {
                        try { last = Long.parseLong(xmp.substring(q1 + 1, q2).trim()); } catch (Exception e) {}
                    }
                }
            }
        }
        return last;
    }

    private static long parseMicroVideoOffset(String xmp) {
        int idx = xmp.indexOf("MicroVideoOffset");
        if (idx < 0) return -1;
        int eq = xmp.indexOf('=', idx);
        if (eq < 0) return -1;
        int q1 = xmp.indexOf('"', eq + 1);
        int q2 = q1 >= 0 ? xmp.indexOf('"', q1 + 1) : -1;
        if (q1 < 0 || q2 <= q1) return -1;
        try { return Long.parseLong(xmp.substring(q1 + 1, q2).trim()); } catch (Exception e) { return -1; }
    }

    private static int findFtyp(byte[] d) {
        // 在 JPEG EOI（FFD9）之后找 ftyp box。动态照片可能含多段 JPEG（Primary + GainMap），
        // 有多个 FFD9，所以从最后一个 EOI 之后开始扫，避免把 JPEG 内部误判为 ftyp。
        // 保险起见同时从整段后半部分扫描（MP4 一定在文件后段）。
        int lastEoi = -1;
        for (int i = 0; i + 1 < d.length; i++) {
            if ((d[i] & 0xFF) == 0xFF && (d[i + 1] & 0xFF) == 0xD9) lastEoi = i + 2;
        }
        int start = Math.max(0, lastEoi);
        for (int i = start; i + 8 <= d.length; i++) {
            if (d[i] == 'f' && d[i + 1] == 't' && d[i + 2] == 'y' && d[i + 3] == 'p') return i;
        }
        // 兜底：从文件后 2/3 处开始扫（有些图 EOI 之后还有 padding / 其他段）
        int start2 = Math.max(0, d.length * 2 / 3);
        for (int i = start2; i + 8 <= d.length; i++) {
            if (d[i] == 'f' && d[i + 1] == 't' && d[i + 2] == 'y' && d[i + 3] == 'p') return i;
        }
        return -1;
    }

    private static boolean startsWithFtyp(byte[] d, int off) {
        return off + 8 <= d.length && d[off] == 'f' && d[off + 1] == 't' && d[off + 2] == 'y' && d[off + 3] == 'p';
    }

    /** 用 MediaExtractor + MediaCodec 解码 MP4，抽 FRAME_COUNT 帧（缩到 MAX_SIDE）。MediaExtractor 不支持字节数组，改用临时文件 */
    private static Bitmap[] decodeFrames(byte[] mp4) {
        java.io.File tmp = null;
        MediaExtractor extractor = new MediaExtractor();
        MediaCodec codec = null;
        Bitmap[] out = null;
        try {
            tmp = java.io.File.createTempFile("riji_lp", ".mp4");
            java.io.FileOutputStream fos = new java.io.FileOutputStream(tmp);
            fos.write(mp4);
            fos.flush();
            fos.close();

            extractor.setDataSource(tmp.getAbsolutePath());
            int videoTrack = -1;
            MediaFormat fmt = null;
            int trackCount = extractor.getTrackCount();
            for (int i = 0; i < trackCount; i++) {
                MediaFormat f = extractor.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) { videoTrack = i; fmt = f; break; }
            }
            if (videoTrack < 0 || fmt == null) { fail("MP4 无视频轨道(共 " + trackCount + " 轨)"); return null; }
            extractor.selectTrack(videoTrack);

            String mime = fmt.getString(MediaFormat.KEY_MIME);
            Log.i(TAG, "视频编码: " + mime);
            codec = MediaCodec.createDecoderByType(mime);
            if (codec == null) { fail("不支持解码 " + mime); return null; }
            codec.configure(fmt, null, null, 0);
            codec.start();

            long durationUs = fmt.containsKey(MediaFormat.KEY_DURATION) ? fmt.getLong(MediaFormat.KEY_DURATION) : 2000000L;
            int w = fmt.containsKey(MediaFormat.KEY_WIDTH) ? fmt.getInteger(MediaFormat.KEY_WIDTH) : 720;
            int h = fmt.containsKey(MediaFormat.KEY_HEIGHT) ? fmt.getInteger(MediaFormat.KEY_HEIGHT) : 720;
            float sc = Math.min(1f, (float) MAX_SIDE / Math.max(w, h));
            int ow = Math.max(2, Math.round(w * sc));
            int oh = Math.max(2, Math.round(h * sc));
            ow -= ow % 2; oh -= oh % 2; // YUV 需要偶数

            // 等间隔目标时间点
            long[] targets = new long[FRAME_COUNT];
            for (int i = 0; i < FRAME_COUNT; i++) targets[i] = (long) (durationUs * (i + 0.5) / FRAME_COUNT);

            java.util.ArrayList<Bitmap> frames = new java.util.ArrayList<Bitmap>();
            int nextFrame = 0;
            boolean inputDone = false;
            boolean outputDone = false;
            long lastPts = -1;

            while (!outputDone) {
                if (!inputDone) {
                    int inIdx = codec.dequeueInputBuffer(10000);
                    if (inIdx >= 0) {
                        ByteBuffer inBuf = codec.getInputBuffer(inIdx);
                        int sz = extractor.readSampleData(inBuf, 0);
                        if (sz < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            long pts = extractor.getSampleTime();
                            codec.queueInputBuffer(inIdx, 0, sz, pts, 0);
                            extractor.advance();
                        }
                    }
                }
                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                int outIdx = codec.dequeueOutputBuffer(info, 10000);
                if (outIdx >= 0) {
                    boolean render = info.size > 0;
                    if (render) {
                        lastPts = info.presentationTimeUs;
                        // 命中目标时间点就解码出帧
                        if (nextFrame < FRAME_COUNT && lastPts >= targets[nextFrame]) {
                            Bitmap b = yuvToBitmap(codec, outIdx, info, ow, oh);
                            if (b != null) { frames.add(b); }
                            while (nextFrame < FRAME_COUNT && lastPts >= targets[nextFrame]) nextFrame++;
                        }
                    }
                    // 未配置 surface，渲染标记必须为 false；帧已通过 getOutputImage 拿到，直接释放
                    codec.releaseOutputBuffer(outIdx, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true;
                } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat nf = codec.getOutputFormat();
                    if (nf.containsKey("width")) w = nf.getInteger("width");
                    if (nf.containsKey("height")) h = nf.getInteger("height");
                    float sc2 = Math.min(1f, (float) MAX_SIDE / Math.max(w, h));
                    int ow2 = Math.max(2, Math.round(w * sc2)); ow2 -= ow2 % 2;
                    int oh2 = Math.max(2, Math.round(h * sc2)); oh2 -= oh2 % 2;
                    if (ow2 != ow || oh2 != oh) { ow = ow2; oh = oh2; }
                }
            }
            if (frames.size() < 2) { fail("只抽出 " + frames.size() + " 帧(<2)"); return null; }
            Log.i(TAG, "抽到 " + frames.size() + " 帧");
            out = frames.toArray(new Bitmap[0]);
        } catch (Throwable t) {
            fail("解码异常: " + t.getClass().getSimpleName() + " " + t.getMessage());
            Log.w(TAG, "decodeFrames", t);
            out = null;
        } finally {
            try { if (codec != null) codec.stop(); } catch (Throwable t) {}
            try { if (codec != null) codec.release(); } catch (Throwable t) {}
            try { extractor.release(); } catch (Throwable t) {}
            if (tmp != null) { try { tmp.delete(); } catch (Throwable t) {} }
        }
        return out;
    }

    /** 用 MediaCodec 的输入 buffer 直接做 YUV→RGB 太复杂，这里用 getOutputImage 走 YUV420 */
    private static Bitmap yuvToBitmap(MediaCodec codec, int outIdx, MediaCodec.BufferInfo info, int ow, int oh) {
        try {
            android.media.Image img = codec.getOutputImage(outIdx);
            if (img == null) return null;
            try {
                Bitmap b = yuv420ToBitmap(img, ow, oh);
                return b;
            } finally { img.close(); }
        } catch (Throwable t) { return null; }
    }

    private static Bitmap yuv420ToBitmap(android.media.Image image, int ow, int oh) {
        try {
            // 简化：用 YUV_420_888 的三个 plane 取亮度+色度，逐像素转 RGB（慢但稳）
            android.media.Image.Plane[] planes = image.getPlanes();
            ByteBuffer yBuf = planes[0].getBuffer();
            ByteBuffer uBuf = planes[1].getBuffer();
            ByteBuffer vBuf = planes[2].getBuffer();
            int yPixStride = planes[0].getPixelStride();
            int yRowStride = planes[0].getRowStride();
            int uPixStride = planes[1].getPixelStride();
            int vPixStride = planes[2].getPixelStride();
            int uRowStride = planes[1].getRowStride();
            int vRowStride = planes[2].getRowStride();

            int uLimit = uBuf.limit();
            int vLimit = vBuf.limit();
            if (uLimit <= 0) uLimit = 1;
            if (vLimit <= 0) vLimit = 1;
            int[] argb = new int[ow * oh];
            for (int j = 0; j < oh; j++) {
                for (int i = 0; i < ow; i++) {
                    int yi = Math.min(j * yRowStride + i * yPixStride, yBuf.limit() - 1);
                    int y = yBuf.get(yi) & 0xFF;
                    int ui = Math.min((j / 2) * uRowStride + (i / 2) * uPixStride, uLimit - 1);
                    int vi = Math.min((j / 2) * vRowStride + (i / 2) * vPixStride, vLimit - 1);
                    int u = (uBuf.get(ui) & 0xFF) - 128;
                    int v = (vBuf.get(vi) & 0xFF) - 128;
                    int r = y + (int) (1.402f * v);
                    int g = y - (int) (0.344f * u + 0.714f * v);
                    int b = y + (int) (1.772f * u);
                    r = clamp(r); g = clamp(g); b = clamp(b);
                    argb[j * ow + i] = 0xFF000000 | (r << 16) | (g << 8) | b;
                }
            }
            Bitmap bm = Bitmap.createBitmap(ow, oh, Bitmap.Config.ARGB_8888);
            bm.setPixels(argb, 0, ow, 0, 0, ow, oh);
            return bm;
        } catch (Throwable t) { return null; }
    }

    private static int clamp(int v) { return v < 0 ? 0 : (v > 255 ? 255 : v); }

    /* ==================== GIF 编码（自写 LZW + 调色板量化） ==================== */

    private static byte[] encodeGif(Bitmap[] frames, int delayCs) {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            int w = frames[0].getWidth();
            int h = frames[0].getHeight();

            // 头部
            writeBytes(out, "GIF89a".getBytes("ISO-8859-1"));
            writeShort(out, w);
            writeShort(out, h);
            // 全局调色板用第一帧的 256 色
            out.write(0xF7); // GCT flag + 256 色
            out.write(0);    // bg color index
            out.write(0);    // aspect
            int[] palette = buildPalette(frames);
            writePalette(out, palette);

            // NETSCAPE 循环扩展
            out.write(0x21); out.write(0xFF); out.write(0x0B);
            writeBytes(out, "NETSCAPE2.0".getBytes("ISO-8859-1"));
            out.write(0x03); out.write(0x01);
            writeShort(out, 0); // 无限循环
            out.write(0x00);

            for (Bitmap bm : frames) {
                // 图形控制扩展
                out.write(0x21); out.write(0xF9); out.write(0x04);
                out.write(0x04); // 无透明、无处置
                writeShort(out, delayCs);
                out.write(0x00); // 透明色索引
                out.write(0x00);

                // 图像描述符
                out.write(0x2C);
                writeShort(out, 0); writeShort(out, 0);
                writeShort(out, w); writeShort(out, h);
                out.write(0x00); // 无局部调色板

                // 像素 → 调色板索引
                int[] px = new int[w * h];
                bm.getPixels(px, 0, w, 0, 0, w, h);
                byte[] indices = quantizeToPalette(px, palette);
                byte[] lzw = lzwEncode(indices, 8);
                // LZW 最小码长 8
                out.write(8);
                // 分块写（最多 255 字节一块）
                int pos = 0;
                while (pos < lzw.length) {
                    int chunk = Math.min(255, lzw.length - pos);
                    out.write(chunk);
                    out.write(lzw, pos, chunk);
                    pos += chunk;
                }
                out.write(0x00); // 块结束
            }
            out.write(0x3B); // trailer
            return out.toByteArray();
        } catch (Throwable t) {
            Log.w(TAG, "encodeGif", t);
            return null;
        }
    }

    private static int[] buildPalette(Bitmap[] frames) {
        // 简单中位切分量化到 256 色：合并所有帧像素，做颜色桶
        java.util.HashMap<Integer, Integer> hist = new java.util.HashMap<Integer, Integer>();
        for (Bitmap bm : frames) {
            int w = bm.getWidth(), h = bm.getHeight();
            int[] px = new int[w * h];
            bm.getPixels(px, 0, w, 0, 0, w, h);
            for (int c : px) {
                int rgb = c & 0xFFFFFF;
                Integer v = hist.get(rgb);
                hist.put(rgb, v == null ? 1 : v + 1);
            }
        }
        // 取出现频率最高的 255 色 + 一个备用
        java.util.List<java.util.Map.Entry<Integer, Integer>> list =
                new java.util.ArrayList<java.util.Map.Entry<Integer, Integer>>(hist.entrySet());
        java.util.Collections.sort(list, new java.util.Comparator<java.util.Map.Entry<Integer, Integer>>() {
            public int compare(java.util.Map.Entry<Integer, Integer> a, java.util.Map.Entry<Integer, Integer> b) {
                return b.getValue() - a.getValue();
            }
        });
        int[] pal = new int[256];
        int n = 0;
        for (java.util.Map.Entry<Integer, Integer> e : list) {
            if (n >= 256) break;
            pal[n++] = e.getKey();
        }
        // 不足 256 用黑补满
        for (; n < 256; n++) pal[n] = 0;
        return pal;
    }

    private static byte[] quantizeToPalette(int[] px, int[] palette) {
        byte[] out = new byte[px.length];
        // 预计算调色板 RGB
        int[] pr = new int[256], pg = new int[256], pb = new int[256];
        for (int i = 0; i < 256; i++) {
            int c = palette[i];
            pr[i] = (c >> 16) & 0xFF; pg[i] = (c >> 8) & 0xFF; pb[i] = c & 0xFF;
        }
        for (int i = 0; i < px.length; i++) {
            int c = px[i];
            int r = (c >> 16) & 0xFF, g = (c >> 8) & 0xFF, b = c & 0xFF;
            int best = 0, bestDist = Integer.MAX_VALUE;
            for (int k = 0; k < 256; k++) {
                int dr = r - pr[k], dg = g - pg[k], db = b - pb[k];
                int d = dr * dr + dg * dg + db * db;
                if (d < bestDist) { bestDist = d; best = k; if (d == 0) break; }
            }
            out[i] = (byte) best;
        }
        return out;
    }

    private static byte[] lzwEncode(byte[] indices, int minCodeSize) {
        // 标准 GIF LZW 编码（变长码，从 minCodeSize+1 位开始，clear=1<<minCodeSize, eoi=clear+1）
        int clearCode = 1 << minCodeSize;
        int eoiCode = clearCode + 1;
        int nextCode = eoiCode + 1;
        int codeSize = minCodeSize + 1;

        java.util.HashMap<Integer, Integer> dict = new java.util.HashMap<Integer, Integer>();
        for (int i = 0; i < clearCode; i++) dict.put(i, i);

        ByteArrayOutputStream bits = new ByteArrayOutputStream();
        BitWriter bw = new BitWriter(bits);

        bw.write(clearCode, codeSize);
        int cur = indices[0] & 0xFF;
        for (int i = 1; i < indices.length; i++) {
            int next = indices[i] & 0xFF;
            int key = (cur << 8) | next;
            if (dict.containsKey(key)) {
                cur = key;
            } else {
                bw.write(cur, codeSize);
                if (nextCode < 4096) {
                    dict.put(key, nextCode++);
                    if (nextCode > (1 << codeSize) && codeSize < 12) codeSize++;
                } else {
                    bw.write(clearCode, codeSize);
                    dict.clear();
                    for (int j = 0; j < clearCode; j++) dict.put(j, j);
                    nextCode = eoiCode + 1;
                    codeSize = minCodeSize + 1;
                }
                cur = next;
            }
        }
        bw.write(cur, codeSize);
        bw.write(eoiCode, codeSize);
        bw.flush();
        return bits.toByteArray();
    }

    private static final class BitWriter {
        final ByteArrayOutputStream out;
        int bitBuf = 0, bitCount = 0;
        BitWriter(ByteArrayOutputStream o) { out = o; }
        void write(int value, int nbits) {
            bitBuf |= value << bitCount;
            bitCount += nbits;
            while (bitCount >= 8) {
                out.write(bitBuf & 0xFF);
                bitBuf >>= 8;
                bitCount -= 8;
            }
        }
        void flush() {
            if (bitCount > 0) { out.write(bitBuf & 0xFF); bitBuf = 0; bitCount = 0; }
        }
    }

    private static void writeBytes(ByteArrayOutputStream out, byte[] b) { out.write(b, 0, b.length); }
    private static void writeShort(ByteArrayOutputStream out, int v) { out.write(v & 0xFF); out.write((v >> 8) & 0xFF); }
    private static void writePalette(ByteArrayOutputStream out, int[] pal) {
        for (int i = 0; i < 256; i++) {
            int c = pal[i];
            out.write((c >> 16) & 0xFF);
            out.write((c >> 8) & 0xFF);
            out.write(c & 0xFF);
        }
    }
}
