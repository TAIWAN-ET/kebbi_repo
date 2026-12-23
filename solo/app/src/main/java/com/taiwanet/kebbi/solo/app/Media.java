package com.taiwanet.kebbi.solo.app;

import android.content.Context;
import android.graphics.Rect;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;

import com.taiwanet.kebbi.solo.BeatTracker;
import com.taiwanet.kebbi.solo.Frame;
import com.taiwanet.kebbi.solo.YuvFrame;

import java.io.IOException;
import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;

/** 用硬體解碼器依序讀影片與音樂。依序解碼每幀只解一次，不像 MediaMetadataRetriever 每次都從關鍵幀重解。 */
final class Media {

    private static final int TIMEOUT_US = 10_000;

    interface FrameSink {
        /** frame 只在這次呼叫中有效。 @return false = 停止 */
        boolean onFrame(Frame frame, long tMs, long durationMs);
    }

    interface Cancel {
        boolean cancelled();
    }

    private interface Output {
        boolean accept(MediaCodec codec, int index, MediaCodec.BufferInfo info);
    }

    private Media() {
    }

    /** 每 stepMs 取一幀。 */
    static void video(Context context, Uri uri, long stepMs, FrameSink sink) throws IOException {
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(context, uri, null);
            MediaFormat format = select(ex, "video/");
            if (format == null) {
                throw new IOException("檔案裡沒有影像");
            }
            int rotation = format.containsKey(MediaFormat.KEY_ROTATION) ? format.getInteger(MediaFormat.KEY_ROTATION) : 0;
            long duration = format.containsKey(MediaFormat.KEY_DURATION) ? format.getLong(MediaFormat.KEY_DURATION) / 1000 : 0;
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
            long[] due = {0};
            decode(ex, format, (codec, index, info) -> {
                long t = info.presentationTimeUs / 1000;
                if (t + 1 < due[0]) {
                    return true;
                }
                due[0] = Math.max(due[0] + stepMs, t + stepMs / 2);
                try (Image image = codec.getOutputImage(index)) {
                    return image == null || sink.onFrame(wrap(image, rotation), t, duration);
                }
            });
        } finally {
            ex.release();
        }
    }

    /** @return 節拍；沒有音軌或找不到穩定節拍時為 null */
    static BeatTracker.Result beats(Context context, Uri uri, Cancel cancel) throws IOException {
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(context, uri, null);
            MediaFormat format = select(ex, "audio/");
            if (format == null) {
                return null;
            }
            BeatTracker[] tracker = {null};
            float[][] mono = {new float[4096]};
            decode(ex, format, (codec, index, info) -> {
                MediaFormat f = codec.getOutputFormat(index);
                int channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                if (tracker[0] == null) {
                    tracker[0] = new BeatTracker(f.getInteger(MediaFormat.KEY_SAMPLE_RATE));
                }
                ByteBuffer buffer = codec.getOutputBuffer(index);
                if (buffer == null || info.size == 0) {
                    return !cancel.cancelled();
                }
                Buffer range = buffer;          // Android 9 的 ByteBuffer 沒有自己的 position()/limit()
                range.limit(info.offset + info.size);
                range.position(info.offset);
                ShortBuffer pcm = buffer.order(ByteOrder.nativeOrder()).asShortBuffer();
                int n = pcm.remaining() / channels;
                if (mono[0].length < n) {
                    mono[0] = new float[n];
                }
                for (int i = 0; i < n; i++) {
                    float sum = 0f;
                    for (int c = 0; c < channels; c++) {
                        sum += pcm.get();
                    }
                    mono[0][i] = sum / channels / 32768f;
                }
                tracker[0].feed(mono[0], n);
                return !cancel.cancelled();
            });
            return tracker[0] == null || cancel.cancelled() ? null : tracker[0].finish();
        } finally {
            ex.release();
        }
    }

    static YuvFrame wrap(Image image, int rotation) {
        Image.Plane[] p = image.getPlanes();
        Rect crop = image.getCropRect();
        return new YuvFrame(p[0].getBuffer(), p[0].getRowStride(), p[0].getPixelStride(), p[1].getBuffer(),
                p[2].getBuffer(), p[1].getRowStride(), p[1].getPixelStride(), crop.left, crop.top,
                crop.width(), crop.height(), rotation);
    }

    private static MediaFormat select(MediaExtractor ex, String type) {
        for (int i = 0; i < ex.getTrackCount(); i++) {
            MediaFormat f = ex.getTrackFormat(i);
            String mime = f.getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith(type)) {
                ex.selectTrack(i);
                return f;
            }
        }
        return null;
    }

    private static void decode(MediaExtractor ex, MediaFormat format, Output output) throws IOException {
        MediaCodec codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME));
        try {
            codec.configure(format, null, null, 0);
            codec.start();
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean fed = false;
            while (true) {
                while (!fed) {
                    int in = codec.dequeueInputBuffer(0);
                    if (in < 0) {
                        break;
                    }
                    ByteBuffer buffer = codec.getInputBuffer(in);
                    int n = buffer == null ? -1 : ex.readSampleData(buffer, 0);
                    if (n < 0) {
                        codec.queueInputBuffer(in, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        fed = true;
                    } else {
                        codec.queueInputBuffer(in, 0, n, ex.getSampleTime(), 0);
                        ex.advance();
                    }
                }
                int out = codec.dequeueOutputBuffer(info, TIMEOUT_US);
                if (out < 0) {
                    continue;
                }
                boolean more = info.size == 0 || output.accept(codec, out, info);
                codec.releaseOutputBuffer(out, false);
                if (!more || (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    return;
                }
            }
        } catch (IllegalStateException e) {         // MediaCodec.CodecException 也在內
            throw new IOException("解碼失敗：" + e.getMessage(), e);
        } finally {
            codec.release();
        }
    }
}
