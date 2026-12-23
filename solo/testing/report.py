"""把結果寫成人看的 Markdown。"""
import time

from images import LABELS

NAMES = {
    "accuracy": "表情答對的比例", "balancedAccuracy": "各表情答對比例的平均", "stableAccuracy": "穩定後的表情答對的比例",
    "personFound": "看到人的比例", "faceFound": "看到臉的比例", "falseFace": "沒有人卻說有臉的比例",
    "images": "照片張數", "unreadable": "讀不到的張數", "frames": "分析的幀數",
    "poseMs": "姿態耗時（ms）", "poseMsP95": "姿態耗時，95% 在此以內", "faceMs": "表情耗時（ms）",
    "faceMsP95": "表情耗時，95% 在此以內", "fps": "每秒姿態次數", "faceFps": "每秒表情次數",
    "captureToPoseMs": "拍到畫面到算出姿態（ms）", "captureToPoseMsP95": "同上，95% 在此以內",
    "captureToFaceMs": "拍到畫面到算出表情（ms）", "captureToFaceMsP95": "同上，95% 在此以內",
    "reactionMs": "換圖到穩定表情跟著換（ms）", "reactionMsP95": "同上，95% 在此以內",
    "switchesPerMinute": "穩定後的表情每分鐘換幾次", "timePerVideoTime": "分析時間是影片長度的幾倍",
    "pcLabelAgreement": "表情和電腦一致的比例", "pcPointDiff": "關鍵點和電腦差多少（佔畫面長邊 %）",
    "pcPointDiffP95": "同上，95% 在此以內", "memoryMb": "App 佔用記憶體（MB）", "cpuCores": "平均用掉幾顆核心",
    "connectMs": "連上女媧相機服務（ms）", "processMs": "女媧自己回報的處理時間（ms）",
    "processMsP95": "同上，95% 在此以內", "togetherOurFrames": "同時開鏡頭時我們收到的幀數",
    "togetherNuwaRunning": "同時開鏡頭時女媧還有沒有結果（1 = 有）", "animationsVisible": "看得出變化的動畫比例",
    "faceLatencyMs": "送出換臉到臉變到一半（ms，中位數）", "faceOnsetMs": "送出換臉到臉開始變（ms，中位數）",
    "faceLatencyMsMax": "送出換臉到臉變到一半，最慢的一次（ms）", "webcamFps": "webcam 每秒幀數"}
PREFIXES = {"faceLatencyMs.": "{} 換臉延遲（ms，中位數）", "recall.": "{} 的照片答對的比例", "precision.": "說是 {} 時真的對的比例", "perSecond.": "女媧 {} 每秒結果數"}


def title(key):
    for prefix, text in PREFIXES.items():
        if key.startswith(prefix):
            return text.format(key[len(prefix):])
    return NAMES.get(key, key)


def verdict(r):
    if "error" in r:
        return "失敗：" + r["error"]
    if not r["limits"]:
        return "完成"
    bad = [x for x in r["limits"] if not x["ok"]]
    return "達標" if not bad else "未達標：" + "、".join(title(x["metric"]) for x in bad)


def summary(r):
    keys = ("accuracy", "faceFound", "personFound", "fps", "poseMs", "faceMs", "reactionMs", "timePerVideoTime", "animationsVisible",
            "faceLatencyMs")
    values = [f"{title(k)} {r['metrics'][k]}" for k in keys if r["metrics"].get(k) is not None]
    return "   " + "；".join([verdict(r), *values])


def wanted(x):
    low, high = x["low"], x["high"]
    return f"{low} 到 {high}" if low is not None and high is not None else f"至少 {low}" if high is None else f"最多 {high}"


def markdown(results):
    out = [f"# Kebbi 測試報告\n\n{time.strftime('%Y-%m-%d %H:%M')}\n", "| 項目 | 在哪裡跑 | 結果 |", "|---|---|---|"]
    out += [f"| {r['name']} | {r['device']} | {cell(verdict(r))} |" for r in results]
    for r in results:
        d, rep = r["details"], r["report"]
        out.append(f"\n## {r['name']}\n\n{verdict(r)}" + (f"。模型：{rep['engine']}" if "engine" in rep else ""))
        limits = {x["metric"]: x for x in r["limits"]}
        rows = [(k, v) for k, v in {**{k: None for k in limits}, **r["metrics"]}.items() if v is not None or k in limits]
        if rows:
            out += ["", "| 指標 | 數值 | 目標 |", "|---|---|---|"]
            for k, v in rows:
                x = limits.get(k)
                out.append(f"| {title(k)} | {'沒有資料' if v is None else v} | "
                           + (f"{wanted(x)}{'' if x['ok'] else '，**沒達到**'}" if x else "") + " |")
        if d.get("confusion"):
            seen = [n for n in LABELS if n in d["confusion"]]
            out += ["", "每一列是正確答案，每一欄是辨識結果：", "", "| | " + " | ".join(LABELS) + " | 沒看到臉 |", "|---" * 7 + "|"]
            out += [f"| {n} | " + " | ".join(str(d["confusion"][n].get(p, 0)) for p in (*LABELS, "None")) + " |" for n in seen]
        if d.get("wrong"):
            out += ["", "答錯的照片：", ""] + [f"- `{w['file']}`：應該是 {w['expected']}，結果是 {w['got'] or '沒看到臉'}"
                                             for w in d["wrong"][:50]]
        if d.get("animations"):
            out += ["", "| 動畫 | API | 平常的變化 | 播放時的變化 | 看得出來 |", "|---|---|---|---|---|"]
            out += [f"| {x['name']} | {x['api']} | {x['usual']} | {x['change']} | {'是' if x['visible'] else '否'} |" for x in d["animations"]]
        if d.get("latency"):
            cam = d.get("webcam", {})
            out += ["", "換臉延遲（webcam 拍 Kebbi 螢幕，從 face_start 事件算起；「變到一半」適合拿來設 LEAD_MS）：", "",
                    "| 動畫 | API | 播放次數 | 看得出來的次數 | 開始變（ms） | 變到一半（ms） | 變到一半最快～最慢 |",
                    "|---|---|---|---|---|---|---|"]
            out += [f"| {x['name']} | {x['api']} | {x['plays']} | {x['visible']} | {dash(x['onsetMs'])} | {dash(x['halfMs'])} | "
                    + (f"{x['halfMinMs']}～{x['halfMaxMs']}" if x["halfMinMs"] is not None else "-") + " |"
                    for x in d["latency"]]
            out += ["", f"webcam {cam.get('frames')} 幀、畫面 {'×'.join(map(str, cam.get('size') or ['?']))}、範圍 {cam.get('roi') or '整個畫面'}、"
                    f"{'時間來自驅動程式' if cam.get('driverTimestamps') else '時間是取到幀的當下（會偏晚約一幀）'}、"
                    f"測試前後對時差了 {cam.get('clockDriftMs')} ms。"]
            bad = [p for p in d.get("plays", []) if p.get("error")]
            if bad:
                out += [f"- {p['name']}（{p['api']}）：{p['error']}" for p in bad[:20]]
        if d.get("examples"):
            out += ["", "女媧回傳的內容，每種一筆：", ""] + [f"- {k}：`{str(v)[:300]}`" for k, v in d["examples"].items()]
        both = d.get("together")
        if both and both.get("ourError"):
            out += ["", f"同時開鏡頭時我們這邊的錯誤：{both['ourError']}"]
        if r["case"] == "info" and "error" not in r:
            out += ["", "| 項目 | 內容 |", "|---|---|"] + [f"| {k} | {cell(v)} |" for k, v in rep.items()]
    return "\n".join(out) + "\n"


def dash(x):
    return "-" if x is None else x


def cell(x):
    return str(x).replace("|", "\\|").replace("\n", " ")
