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
    "togetherNuwaRunning": "同時開鏡頭時女媧還有沒有結果（1 = 有）", "animationsVisible": "看得出變化的動畫比例"}
PREFIXES = {"recall.": "{} 的照片答對的比例", "precision.": "說是 {} 時真的對的比例", "perSecond.": "女媧 {} 每秒結果數"}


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
    keys = ("accuracy", "faceFound", "personFound", "fps", "poseMs", "faceMs", "reactionMs", "timePerVideoTime", "animationsVisible")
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
        if d.get("examples"):
            out += ["", "女媧回傳的內容，每種一筆：", ""] + [f"- {k}：`{str(v)[:300]}`" for k, v in d["examples"].items()]
        both = d.get("together")
        if both and both.get("ourError"):
            out += ["", f"同時開鏡頭時我們這邊的錯誤：{both['ourError']}"]
        if r["case"] == "info" and "error" not in r:
            out += ["", "| 項目 | 內容 |", "|---|---|"] + [f"| {k} | {cell(v)} |" for k, v in rep.items()]
    return "\n".join(out) + "\n"


def cell(x):
    return str(x).replace("|", "\\|").replace("\n", " ")
