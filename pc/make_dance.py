"""一鍵產生 Kebbi 舞蹈腳本：影片 → landmark / 臉部 CSV → dance_script.json。

    python make_dance.py ..\\video_push\\dream_01.mp4
    python make_dance.py dream_01.mp4 --max-seconds 10 --out-dir out/dream_01

流程：
1. extract_pose.py：Python + MediaPipe 抽 33 點（normalized + world）
   extract_face.py：MediaPipe Face Landmarker 抽臉部 blendshape（用姿態框頭；--no-face 可關掉）
2. 編譯 App 內的純 Java 類別 + pc/java 的 DanceScriptGenerator（javac，只編不打包）
3. 執行 DanceScriptGenerator：PoseAnalyzer → RobotMapper → DanceScriptBuilder，
   FaceExpressionAnalyzer → FaceScriptBuilder → JSON
4. retime.py：依實機馬達反應（起動延遲、實際轉速、實機限位）重排每顆馬達的送出時間與速度
   （--no-retime 可關掉；重排前的腳本留在 dance_script.raw.json）

產出的 dance_script.json 就是要送給 Kebbi 播放的檔案。
"""

from __future__ import annotations

import argparse
import os
import shutil
import subprocess
import sys
from pathlib import Path

from extract_pose import DEFAULT_MODEL, PC_DIR, extract

APP_SRC = PC_DIR.parent / "app" / "src" / "main" / "java" / "com" / "example" / "myapplication"
BUILD_DIR = PC_DIR / "build" / "classes"
GENERATOR_CLASS = "com.example.myapplication.pc.DanceScriptGenerator"

# App 裡「沒有 import android.*」、PC 可以直接編譯的類別。
# 新增純 Java 類別且 PC 端要用時，加到這裡。
SHARED_SOURCES = [
    "model/*.java",
    "math/*.java",
    "io/*.java",
    "analysis/PoseAnalyzer.java",
    "analysis/FaceExpressionAnalyzer.java",
    "analysis/MotionScriptFactory.java",
    "motion/*.java",
    "robot/RobotMapper.java",
    "robot/RobotMotor.java",
    "robot/MotionPoseMap.java",
    "robot/DanceScriptBuilder.java",
    "robot/DanceScriptPlayer.java",
    "robot/FaceScriptBuilder.java",
    "robot/KebbiFaceMap.java",
    "net/*.java",
]
# 獨立版核心裡電腦連線版也要用的純 Java 類別（表情規則與換臉參數只有這一份）
SOLO_SHARED_SOURCES = [
    PC_DIR.parent / "solo" / "core" / "src" / "main" / "java" / "com" / "taiwanet" / "kebbi" / "solo" / "FaceRules.java",
]


def find_jdk_tool(name: str) -> str:
    """找 javac / java：JAVA_HOME → Gradle 下載的 JDK → Android Studio 內建 → PATH。"""
    exe = name + (".exe" if os.name == "nt" else "")
    candidates: list[Path] = []
    if os.environ.get("JAVA_HOME"):
        candidates.append(Path(os.environ["JAVA_HOME"]) / "bin" / exe)
    candidates += sorted((Path.home() / ".gradle" / "jdks").glob(f"*/bin/{exe}"), reverse=True)
    candidates += [
        Path(r"C:\Program Files\Android\Android Studio\jbr\bin") / exe,
        Path("/Applications/Android Studio.app/Contents/jbr/Contents/Home/bin") / exe,
    ]
    for path in candidates:
        if path.is_file():
            return str(path)
    found = shutil.which(name)
    if found:
        return found
    sys.exit(f"找不到 {name}。請安裝 JDK 17+，或設定 JAVA_HOME。")


def compile_java() -> None:
    sources: list[Path] = []
    for pattern in SHARED_SOURCES:
        sources += sorted(APP_SRC.glob(pattern))
    sources += SOLO_SHARED_SOURCES
    sources += sorted((PC_DIR / "java").rglob("*.java"))
    sources += sorted((PC_DIR / "stubs").rglob("*.java"))

    BUILD_DIR.mkdir(parents=True, exist_ok=True)
    argfile = BUILD_DIR.parent / "sources.txt"
    argfile.write_text("\n".join(f'"{s.as_posix()}"' for s in sources), encoding="utf-8")

    # --release 8：產出的 class 用系統 PATH 上較舊的 java（例如 Java 8）也能直接跑 FakeKebbi
    cmd = [find_jdk_tool("javac"), "--release", "8", "-encoding", "UTF-8", "-nowarn", "-implicit:none",
           "-d", str(BUILD_DIR), f"@{argfile}"]
    print(f"[2/3] javac {len(sources)} files")
    subprocess.run(cmd, check=True)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Video -> Kebbi dance_script.json")
    parser.add_argument("video", type=Path)
    parser.add_argument("--out-dir", type=Path, default=None,
                        help="output folder (default: pc/out/<video name>)")
    parser.add_argument("--name", default=None, help="dance name in the script (default: video name)")
    parser.add_argument("--interval", type=int, default=200, help="sampling interval in ms (default 200)")
    parser.add_argument("--max-seconds", type=float, default=None, help="only analyze the first N seconds")
    parser.add_argument("--model", type=Path, default=DEFAULT_MODEL)
    parser.add_argument("--skip-extract", action="store_true",
                        help="reuse existing CSVs in --out-dir (only re-run mapping)")
    parser.add_argument("--no-face", action="store_true",
                        help="skip facial expression recognition (no face events in the script)")
    parser.add_argument("--no-retime", action="store_true",
                        help="keep the generator's fixed timing (do not apply the measured motor model)")
    parser.add_argument("--lead-ms", type=float, default=0.0,
                        help="send every command this many ms earlier (trim if the real robot still looks late)")
    args = parser.parse_args(argv)
    # 子行程（javac / java）的輸出和這裡的 print 交錯時才不會亂序
    sys.stdout.reconfigure(line_buffering=True)

    out_dir = (args.out_dir or PC_DIR / "out" / args.video.stem).resolve()
    name = args.name or args.video.stem
    norm_csv = out_dir / "pose_landmarks.csv"
    world_csv = out_dir / "pose_world_landmarks.csv"
    face_csv = out_dir / "face_blendshapes.csv"
    script_json = out_dir / "dance_script.json"

    # Step1：MediaPipe（最花時間；只調 RobotMapper 參數時可以 --skip-extract 跳過）
    if args.skip_extract:
        if not norm_csv.is_file():
            sys.exit(f"--skip-extract 但找不到 {norm_csv}")
        print(f"[1/3] skip extract, reuse {norm_csv}")
    else:
        print(f"[1/3] MediaPipe: {args.video}")
        _, _, stats = extract(args.video, out_dir, args.interval, args.max_seconds, args.model)
        print(f"      fps={stats['fps']:.2f} sampled={stats['sampled']} detected={stats['detected']}")
        if stats["detected"] == 0:
            sys.exit("影片裡沒有偵測到人。")

    # Step1b：臉部表情（--skip-extract 時沿用舊的 CSV；沒有才跑，例如姿態是 extract_pose3d.py 產的）
    if not args.no_face and not (args.skip_extract and face_csv.is_file()):
        if not args.video.is_file():
            sys.exit(f"找不到影片 {args.video}（不要表情請加 --no-face）")
        from extract_face import extract as extract_face
        print(f"[1/3] MediaPipe Face: {args.video}")
        _, face_stats = extract_face(args.video, out_dir, args.interval, args.max_seconds, pose_csv=norm_csv)
        print(f"      sampled={face_stats['sampled']} face={face_stats['detected']} "
              f"(head crop {face_stats['head']}, full frame {face_stats['full']})")
    elif not args.no_face:
        print(f"[1/3] skip face extract, reuse {face_csv}")

    # Step2：編譯共用的純 Java 程式碼
    compile_java()

    # Step3：產生腳本
    print("[3/3] DanceScriptGenerator")
    world_arg = str(world_csv) if world_csv.is_file() else "-"
    face_arg = str(face_csv) if not args.no_face and face_csv.is_file() else "-"
    subprocess.run([find_jdk_tool("java"), "-cp", str(BUILD_DIR), GENERATOR_CLASS,
                    str(norm_csv), world_arg, str(script_json), name, str(args.interval), face_arg],
                   check=True)

    # Step4：依實機馬達反應重排時間與速度（dance_script.json 換成重排後的，原始的另存）
    if not args.no_retime:
        import json

        import retime
        print("[4/4] retime (measured motor model)")
        raw = json.loads(script_json.read_text(encoding="utf-8"))
        model = retime.motor_model.load()
        if model is None:
            print("      找不到 sim/motor_response.json，略過重排")
            return 0
        new, stats = retime.retime(raw, model, args.lead_ms)
        raw_json = out_dir / "dance_script.raw.json"
        raw_json.write_text(json.dumps(raw, ensure_ascii=False), encoding="utf-8")
        script_json.write_text(json.dumps(new, ensure_ascii=False), encoding="utf-8")
        retime.print_compare(retime.evaluate(raw, raw, model), retime.evaluate(raw, new, model))
        print(f"      steps {len(raw['steps'])} -> {stats['steps']}, "
              f"too fast for the motor {stats['saturated']}, shortened {stats['shortened']}")
        print(f"      wrote {script_json} (original kept as {raw_json.name})")
    return 0


if __name__ == "__main__":
    sys.exit(main())
