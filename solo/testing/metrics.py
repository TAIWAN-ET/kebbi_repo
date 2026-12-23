"""把 events.jsonl 算成指標。只用標準函式庫；每個函式回傳 (指標 dict, 細節 dict)。"""
from collections import Counter

from images import LABELS, NOBODY

SEEN = 0.25     # 同 PoseCleaner 的門檻


def quantile(values, q):
    s = sorted(values)
    return round(s[min(len(s) - 1, int(q * len(s)))], 1) if s else None


def ratio(part, whole):
    return round(part / whole, 3) if whole else None


def person(event):
    return max(event["k"][5][2], event["k"][6][2]) > SEEN


def classify(pairs):
    """pairs：(正確答案, 辨識結果或 None)。沒看到臉也算答錯。"""
    pairs = [p for p in pairs if p[0] in LABELS]
    confusion = {a: Counter(p for t, p in pairs if t == a) for a in LABELS}
    metrics = {"accuracy": ratio(sum(t == p for t, p in pairs), len(pairs))}
    recalls = []
    for n in LABELS:
        total, guessed = sum(confusion[n].values()), sum(confusion[t][n] for t in LABELS)
        if total:
            recalls.append(confusion[n][n] / total)
            metrics[f"recall.{n}"] = ratio(confusion[n][n], total)
        if guessed:
            metrics[f"precision.{n}"] = ratio(confusion[n][n], guessed)
    if recalls:
        metrics["balancedAccuracy"] = round(sum(recalls) / len(recalls), 3)    # 各類張數不同時看這個
    return metrics, {t: {str(p): n for p, n in c.items()} for t, c in confusion.items() if c}


def images(events, photos):
    by_file = {e["file"]: e for e in events if e["type"] == "image"}
    rows = [(p, by_file[p.file.name]) for p in photos if "k" in by_file.get(p.file.name, {})]
    people = [(p, e) for p, e in rows if p.label != NOBODY]
    nobody = [(p, e) for p, e in rows if p.label == NOBODY]
    metrics, confusion = classify([(p.label, e.get("label")) for p, e in people])
    metrics.update({
        "images": len(rows), "unreadable": len(photos) - len(rows),
        "personFound": ratio(sum(person(e) for _, e in people), len(people)),
        "faceFound": ratio(sum("label" in e for _, e in people), len(people)),
        "falseFace": ratio(sum("label" in e for _, e in nobody), len(nobody)),
        "poseMs": quantile([e["poseMs"] for _, e in rows], 0.5), "poseMsP95": quantile([e["poseMs"] for _, e in rows], 0.95),
        "faceMs": quantile([e["faceMs"] for _, e in rows], 0.5), "faceMsP95": quantile([e["faceMs"] for _, e in rows], 0.95)})
    wrong = [{"file": p.source, "expected": p.label, "got": e.get("label")} for p, e in people
             if p.label in LABELS and e.get("label") != p.label]
    return metrics, {"confusion": confusion, "wrong": wrong,
                     "results": {p.source: {"label": e.get("label"), "s": e.get("s"), "k": e["k"]} for p, e in rows}}


def video(report, poses):
    frames, wall = poses["frames"], report.get("wallMs")
    metrics = {"frames": len(frames), "personFound": ratio(sum(person(f) for f in frames), len(frames)),
               "timePerVideoTime": ratio(wall, report.get("videoMs"))}
    for key in ("poseMs", "faceMs"):
        if key in report:
            metrics[key], metrics[key + "P95"] = report[key]["median"], report[key]["p95"]
    return metrics, {"faceEvents": report.get("faceEvents")}


def camera(events, report, expected=None):
    pose = [e for e in events if e["type"] == "pose"]
    face = [e for e in events if e["type"] == "face"]
    metrics = {
        "fps": report.get("fps"), "faceFps": report.get("faceFps"),
        "personFound": ratio(sum(person(e) for e in pose), len(pose)),
        "faceFound": ratio(sum("label" in e for e in face), len(face)),
        "captureToPoseMs": quantile([e["t"] - e["taken"] for e in pose], 0.5),
        "captureToPoseMsP95": quantile([e["t"] - e["taken"] for e in pose], 0.95),
        "captureToFaceMs": quantile([e["t"] - e["taken"] for e in face], 0.5),
        "captureToFaceMsP95": quantile([e["t"] - e["taken"] for e in face], 0.95)}
    if expected:
        metrics["accuracy"] = ratio(sum(e.get("label") == expected for e in face), len(face))
        metrics["stableAccuracy"] = ratio(sum(e["stable"] == expected for e in face), len(face))
    # 穩定後的表情每分鐘換幾次；對著不變的臉應該接近 0
    minutes = (face[-1]["taken"] - face[0]["taken"]) / 60000 if len(face) > 1 else 0
    changes = sum(a["stable"] != b["stable"] for a, b in zip(face, face[1:]))
    metrics["switchesPerMinute"] = round(changes / minutes, 1) if minutes else None
    return metrics, {"labels": Counter(str(e.get("label")) for e in face)}


def screen(events, report, shown, settle_ms=500):
    """shown：(照片, 開始, 結束)，時間已換算成裝置的時鐘。"""
    # 換圖中間的空白畫面不算
    metrics, _ = camera([e for e in events if e["type"] in ("pose", "face")
                         and any(start + settle_ms <= e["taken"] < end for _, start, end in shown)], report)
    face = [e for e in events if e["type"] == "face"]
    pairs, stable, delays, wrong = [], [], [], []
    for photo, start, end in shown:
        if photo.label not in LABELS:
            continue
        inside = [e for e in face if start + settle_ms <= e["taken"] < end]
        votes = Counter(e.get("label") for e in inside)
        got = votes.most_common(1)[0][0] if votes else None
        pairs.append((photo.label, got))
        stable.append(bool(inside) and inside[-1]["stable"] == photo.label)
        if got != photo.label:
            wrong.append({"file": photo.source, "expected": photo.label, "got": got})
        before = [e for e in face if e["taken"] < start]
        if before and before[-1]["stable"] != photo.label:
            hit = next((e["t"] - start for e in face if start <= e["taken"] < end and e["stable"] == photo.label), None)
            if hit is not None:
                delays.append(hit)
    accuracy, confusion = classify(pairs)
    del metrics["switchesPerMinute"]       # 圖一直在換，這裡沒有意義
    metrics.update(accuracy)
    metrics.update({"images": len(shown), "stableAccuracy": ratio(sum(stable), len(stable)),
                    "reactionMs": quantile(delays, 0.5), "reactionMsP95": quantile(delays, 0.95)})
    return metrics, {"confusion": confusion, "wrong": wrong}


def nuwa(report):
    seconds = report.get("seconds")
    metrics = {"connectMs": report.get("connectMs")}
    for name, n in report.get("outputs", {}).items():
        metrics[f"perSecond.{name}"] = round(n / seconds, 2)
    if "processMs" in report:
        metrics["processMs"], metrics["processMsP95"] = report["processMs"]["median"], report["processMs"]["p95"]
    both = report.get("together")
    if both:
        metrics["togetherOurFrames"], metrics["togetherNuwaRunning"] = both["ourFrames"], int(both["nuwaStillRunning"])
    return metrics, {"together": both}


def agreement(a, b, size):
    """兩次分析同一個畫面差多少：兩邊都有把握的點，距離中位數佔畫面長邊的百分比。 a、b：[(k, k)...] 的兩邊"""
    d = [((p[0] - q[0]) ** 2 + (p[1] - q[1]) ** 2) ** 0.5 / size * 100
         for x, y in zip(a, b) for p, q in zip(x, y) if min(p[2], q[2]) > SEEN]
    return quantile(d, 0.5), quantile(d, 0.95)
