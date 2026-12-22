package com.taiwanet.kebbi.solo;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/** 音樂編舞模式：沒有影片時，依節拍與響度從動作庫挑舞步，每 8 拍換一支，最後鞠躬。 */
public final class Choreographer {

    private static final int PHRASE = 8;
    private static final String ENDING = "bow";

    /** 編好的舞：軌跡、每段是哪支舞步、換臉。 */
    public static final class Dance {
        public JointTrack track;
        public final List<Timeline.Action> actions = new ArrayList<>();
        public final List<Timeline.Face> faces = new ArrayList<>();
    }

    private final Library lib;
    private final Random random;

    public Choreographer(Library lib, long seed) {
        this.lib = lib;
        this.random = new Random(seed);
    }

    public Dance compose(BeatTracker.Result music) {
        int[] beats = music.beats;
        List<int[]> times = new ArrayList<>();          // 關鍵姿勢：{時間}
        List<float[]> poses = new ArrayList<>();
        Dance d = new Dance();
        times.add(new int[]{0});
        poses.add(Library.restPose());

        Library.Move ending = lib.move(ENDING);
        int endAt = Math.max(0, beats.length - 1 - (int) ending.beats);
        List<String> recent = new ArrayList<>();
        String face = "neutral";
        int start = 0;
        while (start < endAt) {
            int length = Math.min(PHRASE, endAt - start);
            Library.Move m = pick(music, start, length, recent);
            recent.add(m.id);
            if (recent.size() > 4) {
                recent.remove(0);
            }
            add(m, m.maxBpm >= music.bpm ? 1f : 2f, beats, start, start + length, times, poses);
            d.actions.add(new Timeline.Action(beats[start], beats[start + length], m.id, 1f));
            String f = m.face.isEmpty() ? "neutral" : m.face;
            if (!f.equals(face)) {
                d.faces.add(new Timeline.Face(Math.max(0, beats[start] - FaceTrack.LEAD_MS), f));
                face = f;
            }
            start += length;
        }
        if (beats.length - 1 - start >= ending.beats) {
            add(ending, 1f, beats, start, beats.length, times, poses);
            d.actions.add(new Timeline.Action(beats[start], beats[beats.length - 1], ending.id, 1f));
        }
        d.track = track(times, poses);
        return d;
    }

    /** 響度決定能量等級，再從「跟得上這個速度、最近沒跳過」的舞步隨機挑。 */
    private Library.Move pick(BeatTracker.Result music, int start, int length, List<String> recent) {
        float e = 0f;
        for (int i = start; i < start + length; i++) {
            e += music.energy[i] / length;
        }
        int want = start == 0 ? 1 : e > 0.7f ? 3 : e > 0.4f ? 2 : 1;
        for (int slack = 0; slack <= 3; slack++) {
            List<Library.Move> ok = new ArrayList<>();
            for (Library.Move m : lib.moves) {
                float scale = m.maxBpm >= music.bpm ? 1f : 2f;
                if (m.loop && Math.abs(m.energy - want) <= slack && m.beats * scale <= PHRASE
                        && m.maxBpm * scale >= music.bpm && !recent.contains(m.id)) {
                    ok.add(m);
                }
            }
            if (!ok.isEmpty()) {
                return ok.get(random.nextInt(ok.size()));
            }
        }
        return lib.move("groove");
    }

    /** 重複舞步填滿 [from, to) 拍；最後一拍留給下一支舞步的起始姿勢。 */
    private static void add(Library.Move m, float scale, int[] beats, int from, int to,
                            List<int[]> times, List<float[]> poses) {
        for (float loop = from; loop < to; loop += m.beats * scale) {
            for (int k = loop == from ? 0 : 1; k < m.keys.size(); k++) {
                float b = loop + m.keys.get(k).beat * scale;
                if (b >= to - 0.01f) {
                    return;
                }
                int t = timeOf(beats, b);
                if (t > times.get(times.size() - 1)[0]) {
                    times.add(new int[]{t});
                    poses.add(m.keys.get(k).q);
                }
            }
        }
    }

    private static int timeOf(int[] beats, float b) {
        int i = Math.min((int) b, beats.length - 1);
        return i + 1 < beats.length ? Math.round(beats[i] + (beats[i + 1] - beats[i]) * (b - i)) : beats[i];
    }

    /** 關鍵姿勢 → 等間隔軌跡；結尾留 1.5 秒回到休息姿勢。 */
    static JointTrack track(List<int[]> times, List<float[]> poses) {
        times.add(new int[]{times.get(times.size() - 1)[0] + 1500});
        poses.add(Library.restPose());
        int step = 50;
        JointTrack t = new JointTrack(step, times.get(times.size() - 1)[0] / step + 1);
        int k = 0;
        for (int i = 0; i < t.q.length; i++) {
            int ms = i * step;
            while (k + 2 < times.size() && times.get(k + 1)[0] <= ms) {
                k++;
            }
            float f = (ms - times.get(k)[0]) / (float) (times.get(k + 1)[0] - times.get(k)[0]);
            for (int m = 1; m <= Motors.COUNT; m++) {
                t.q[i][m] = poses.get(k)[m] + (poses.get(k + 1)[m] - poses.get(k)[m]) * Math.min(1f, f);
            }
        }
        return t;
    }

    /** 依序示範整個動作庫（每支跳到至少 4 拍），用來在模擬或實機上逐支檢查。 */
    public static Dance showcase(Library lib, float bpm) {
        Dance d = new Dance();
        List<int[]> times = new ArrayList<>();
        List<float[]> poses = new ArrayList<>();
        times.add(new int[]{0});
        poses.add(Library.restPose());
        float t = 0f;
        for (Library.Move m : lib.moves) {
            float beat = 60000f / Math.min(bpm, m.maxBpm);
            t += 1200f;                                     // 走到起始姿勢
            int from = Math.round(t);
            int loops = Math.max(1, (int) Math.ceil(4f / m.beats));
            for (int l = 0; l < loops; l++) {
                for (int k = l == 0 ? 0 : 1; k < m.keys.size(); k++) {
                    times.add(new int[]{Math.round(t + (l * m.beats + m.keys.get(k).beat) * beat)});
                    poses.add(m.keys.get(k).q);
                }
            }
            t += loops * m.beats * beat;
            d.actions.add(new Timeline.Action(from, Math.round(t), m.id, 1f));
        }
        d.track = track(times, poses);
        return d;
    }
}
