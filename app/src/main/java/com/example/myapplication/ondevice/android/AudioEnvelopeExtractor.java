package com.example.myapplication.ondevice.android;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;

/**
 * 解影片音軌 → 100 Hz 的音量包絡（RMS），給 {@code BpmEstimator}。
 * 音訊解碼比影像姿態推論便宜得多；沒有音軌時回傳 null，呼叫端退回動作能量。
 */
public final class AudioEnvelopeExtractor {

    public static final float RATE_HZ = 100f;

    private AudioEnvelopeExtractor() {
    }

    public static float[] extract(Context context, Uri video, long maxMs) {
        MediaExtractor ex = new MediaExtractor();
        MediaCodec codec = null;
        try {
            ex.setDataSource(context, video, null);
            int track = -1;
            MediaFormat fmt = null;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat f = ex.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    track = i;
                    fmt = f;
                    break;
                }
            }
            if (track < 0) {
                return null;
            }
            ex.selectTrack(track);
            int sampleRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE);
            int channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
            codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME));
            codec.configure(fmt, null, null, 0);
            codec.start();

            int window = Math.max(1, Math.round(sampleRate / RATE_HZ));
            int maxWindows = (int) (maxMs > 0 ? maxMs / 10 + 1 : 60 * 60 * 100);
            float[] env = new float[Math.min(maxWindows, 1 << 16)];
            int envN = 0;
            double acc = 0;
            int accN = 0;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inDone = false, outDone = false;
            while (!outDone && envN < env.length) {
                if (!inDone) {
                    int in = codec.dequeueInputBuffer(10_000);
                    if (in >= 0) {
                        ByteBuffer buf = codec.getInputBuffer(in);
                        int n = buf == null ? -1 : ex.readSampleData(buf, 0);
                        if (n < 0 || (maxMs > 0 && ex.getSampleTime() > maxMs * 1000L)) {
                            codec.queueInputBuffer(in, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inDone = true;
                        } else {
                            codec.queueInputBuffer(in, 0, n, ex.getSampleTime(), 0);
                            ex.advance();
                        }
                    }
                }
                int out = codec.dequeueOutputBuffer(info, 10_000);
                if (out >= 0) {
                    ByteBuffer ob = codec.getOutputBuffer(out);
                    if (ob != null && info.size > 0) {
                        ob.position(info.offset);
                        ob.limit(info.offset + info.size);
                        ShortBuffer sb = ob.order(ByteOrder.nativeOrder()).asShortBuffer();
                        while (sb.hasRemaining() && envN < env.length) {
                            float s = 0f;
                            for (int c = 0; c < channels && sb.hasRemaining(); c++) {
                                s += sb.get() / 32768f;
                            }
                            s /= channels;
                            acc += s * s;
                            if (++accN >= window) {
                                env[envN++] = (float) Math.sqrt(acc / accN);
                                acc = 0;
                                accN = 0;
                            }
                        }
                    }
                    codec.releaseOutputBuffer(out, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outDone = true;
                    }
                }
            }
            float[] trimmed = new float[envN];
            System.arraycopy(env, 0, trimmed, 0, envN);
            return trimmed;
        } catch (Exception e) {
            return null;
        } finally {
            if (codec != null) {
                try {
                    codec.stop();
                } catch (Exception ignored) {
                }
                codec.release();
            }
            ex.release();
        }
    }
}
