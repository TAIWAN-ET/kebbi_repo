#!/usr/bin/env python3
"""Kebbi 測試站：在這台 Linux 電腦上選分支 → 取得 APK → adb 安裝啟動 → 監看。

只用 Python 標準函式庫。設計給 Claude Code Remote Control 直接呼叫（不需要其他代理服務）。

    python3 station.py branches                 # 列出分支、最新 CI 結果、有沒有現成 APK
    python3 station.py get <分支>               # 取得 APK（快取 / release / CI artifact / 本機編譯）
    python3 station.py deploy <分支>            # 取得 + 安裝 + 啟動 + 抓 log 與截圖
    python3 station.py install <apk檔或分支>
    python3 station.py launch [link|solo|套件名]
    python3 station.py stop [link|solo|套件名]
    python3 station.py status                   # 連線、電量、前景 App、兩個 App 的版本
    python3 station.py shot [輸出.png]          # Kebbi 螢幕截圖
    python3 station.py record <秒> [輸出.mp4]   # Kebbi 螢幕錄影（最多 180 秒）
    python3 station.py cam [輸出.jpg]           # 電腦 webcam 拍 Kebbi 本體（看馬達動作）
    python3 station.py camrec <秒> [--screen]   # webcam 錄影（AVI）＋每幀時間（電腦與 Kebbi 時鐘）
    python3 station.py watch <秒> [間隔秒]      # 定時同時拍螢幕 + webcam，存成一個資料夾
    python3 station.py logcat [秒] [--all]      # 抓 App 的 log（預設只看 App 的 pid）
    python3 station.py adb <任何 adb 參數...>   # 直接下 adb 指令

有兩個 App，用 --app 選（預設 link）：
    link  電腦連線版 com.taiwanet.kebbilink（kebbi.apk）
    solo  機上獨立版 com.taiwanet.kebbisolo（kebbi-solo.apk），例如 deploy master --app=solo
launch、stop、logcat 沒指定時用上次 deploy 的 App。

輸出檔預設放在 kebbi_station/out/。
"""

from __future__ import annotations

import json
import os
import re
import shutil
import subprocess
import sys
import time
import urllib.error
import urllib.request
import zipfile
from pathlib import Path

REPO = "TAIWAN-ET/kebbi_repo"
API = f"https://api.github.com/repos/{REPO}"
DEFAULT_PKG = "com.taiwanet.kebbilink"
# 兩個 App：套件名、release 上的檔名、gradle 編出來的位置
APPS = {
    "link": {"pkg": "com.taiwanet.kebbilink", "asset": "kebbi.apk",
             "build": "app/build/outputs/apk/debug/app-debug.apk"},
    "solo": {"pkg": "com.taiwanet.kebbisolo", "asset": "kebbi-solo.apk",
             "build": "solo/app/build/outputs/apk/debug/solo-app-debug.apk"},
}
CI_BRANCH = re.compile(r"^(master|claude/build-apk-.*|claude/project-thread-.*)$")   # build-apk.yml 會發佈 release 的分支

HERE = Path(__file__).resolve().parent
CACHE = HERE / "cache"          # APK 快取：<分支>-<sha7>.apk
BUILDS = HERE / "builds"        # 本機編譯用的原始碼
OUT = HERE / "out"              # 截圖、錄影、log
SDK = Path.home() / ".kebbi_station" / "android-sdk"   # 本機編譯用、可寫入的 SDK
TOKEN_FILE = Path.home() / ".kebbi_station" / "github_token"


def log(msg: str) -> None:
    print(msg, flush=True)


def stamp() -> str:
    return time.strftime("%Y%m%d-%H%M%S")


def safe(branch: str) -> str:
    return re.sub(r"[^A-Za-z0-9._-]+", "_", branch)


def app_info(app: str) -> dict:
    if app not in APPS:
        raise SystemExit(f"--app 只能是 {'、'.join(APPS)}")
    return APPS[app]


def pkg_of(name: str | None) -> str:
    """link / solo / 套件名 → 套件名；沒給就用上次 deploy 的 App。"""
    if name in APPS:
        return APPS[name]["pkg"]
    if name:
        return name
    meta = CACHE / "last_deploy.json"
    if meta.exists():
        try:
            return json.loads(meta.read_text()).get("pkg") or DEFAULT_PKG
        except ValueError:
            pass
    return DEFAULT_PKG


def release_tag(branch: str) -> str | None:
    """build-apk.yml 的規則：master → kebbi-latest，其他會編的分支各自一個 kebbi-br-<名稱>。"""
    if branch == "master":
        return "kebbi-latest"
    if CI_BRANCH.match(branch):
        return "kebbi-br-" + re.sub(r"[^A-Za-z0-9._-]", "-", branch.removeprefix("claude/"))
    return None


# ---------- GitHub ----------

def token() -> str | None:
    t = os.environ.get("GITHUB_TOKEN")
    if t:
        return t.strip()
    if TOKEN_FILE.exists():
        return TOKEN_FILE.read_text().strip() or None
    if shutil.which("gh"):   # 已經 gh auth login 的話直接借用登入
        p = subprocess.run(["gh", "auth", "token"], capture_output=True, text=True)
        if p.returncode == 0 and p.stdout.strip():
            return p.stdout.strip()
    return None


def gh(path: str, auth: bool = False):
    url = path if path.startswith("http") else API + path
    req = urllib.request.Request(url, headers={"Accept": "application/vnd.github+json",
                                               "User-Agent": "kebbi-station"})
    t = token()
    if t:
        req.add_header("Authorization", f"Bearer {t}")
    with urllib.request.urlopen(req, timeout=30) as r:
        return json.load(r)


def download(url: str, dest: Path, auth: bool = False) -> Path:
    req = urllib.request.Request(url, headers={"User-Agent": "kebbi-station"})
    if auth:
        t = token()
        if not t:
            raise RuntimeError("需要 GitHub token")
        req.add_header("Authorization", f"Bearer {t}")
        # artifact 會轉址到 Azure 儲存空間；帶著 GitHub token 過去會被回 401，所以轉址後不帶 token
        class NoAuthRedirect(urllib.request.HTTPRedirectHandler):
            def redirect_request(self, req, fp, code, msg, headers, newurl):
                new = super().redirect_request(req, fp, code, msg, headers, newurl)
                if new is not None:
                    new.remove_header("Authorization")
                return new
        opener = urllib.request.build_opener(NoAuthRedirect)
    else:
        opener = urllib.request.build_opener()
    dest.parent.mkdir(parents=True, exist_ok=True)
    tmp = dest.with_suffix(dest.suffix + ".part")
    with opener.open(req, timeout=120) as r, open(tmp, "wb") as f:
        shutil.copyfileobj(r, f)
    tmp.replace(dest)
    return dest


def branches() -> list[dict]:
    return gh("/branches?per_page=100")


def head_sha(branch: str) -> str:
    return gh(f"/branches/{urllib.request.quote(branch, safe='')}")["commit"]["sha"]


def latest_run(branch: str, sha: str | None = None) -> dict | None:
    q = f"/actions/runs?branch={urllib.request.quote(branch, safe='')}&per_page=20"
    for r in gh(q).get("workflow_runs", []):
        if sha and r["head_sha"] != sha:
            continue
        return r
    return None


def release_build(tag: str) -> tuple[dict, dict[str, str]] | None:
    """release 的 build-info.txt（commit=、branch=、run=、built_at=）與各檔案的下載網址。
    target_commitish 是 release 建立時的 commit，之後每次編譯只覆蓋檔案，所以要看 build-info.txt。"""
    try:
        rel = gh(f"/releases/tags/{tag}")
    except urllib.error.HTTPError:
        return None
    assets = {a["name"]: a["browser_download_url"] for a in rel.get("assets", [])}
    info: dict = {}
    if "build-info.txt" in assets:
        req = urllib.request.Request(assets["build-info.txt"], headers={"User-Agent": "kebbi-station"})
        with urllib.request.urlopen(req, timeout=30) as r:
            text = r.read().decode("utf-8", "replace")
        info = dict(line.strip().split("=", 1) for line in text.splitlines() if "=" in line)
    return info, assets


# ---------- 取得 APK ----------

def cache_path(branch: str, sha: str, app: str) -> Path:
    return CACHE / f"{safe(branch)}-{sha[:7]}{'' if app == 'link' else '-' + app}.apk"


def get_apk(branch: str, source: str = "auto", app: str = "link") -> Path:
    info = app_info(app)
    sha = head_sha(branch)
    short = sha[:7]
    dest = cache_path(branch, sha, app)
    log(f"分支 {branch} 最新 commit {short}，App：{app}（{info['asset']}）")
    if dest.exists() and source in ("auto", "cache"):
        log(f"用快取：{dest}")
        return dest

    errors = []
    if source in ("auto", "release"):
        # 每個會編的分支都有自己的 release（master 是 kebbi-latest），build-info.txt 寫著是哪個 commit 編的
        tag = release_tag(branch)
        try:
            rel = release_build(tag) if tag else None
            if not tag:
                errors.append("這個分支不會發佈 release（只有 master、claude/build-apk-*、claude/project-thread-*）")
            elif not rel:
                errors.append(f"還沒有 {tag} release（CI 還沒成功跑完過？）")
            elif info["asset"] not in rel[1]:
                errors.append(f"{tag} release 裡沒有 {info['asset']}")
            elif not rel[0].get("commit"):
                errors.append(f"{tag} release 沒有 build-info.txt，無法確認是哪個 commit 編的")
            elif rel[0]["commit"] != sha:
                errors.append(f"{tag} release 是 {rel[0]['commit'][:7]} 編的，不是最新的 {short}（CI 可能還在跑）")
            else:
                log(f"下載 {tag} release 的 {info['asset']}（{rel[0].get('built_at', '')} 編譯）")
                return download(rel[1][info["asset"]], dest)
        except Exception as e:  # noqa: BLE001
            errors.append(f"release：{e}")

    if source in ("auto", "artifact"):
        run = latest_run(branch, sha)
        if not run:
            errors.append("這個 commit 沒有 CI 紀錄（分支名稱不符合 build-apk.yml 的觸發規則？）")
        elif run["conclusion"] != "success":
            errors.append(f"CI 狀態 {run['status']}/{run['conclusion']}：{run['html_url']}")
        elif not token():
            errors.append(f"CI 有 APK 但下載 artifact 需要 GitHub token（放在 {TOKEN_FILE}）")
        else:
            arts = gh(f"/actions/runs/{run['id']}/artifacts")["artifacts"]
            arts = [a for a in arts if not a["expired"]]
            if arts:
                log(f"下載 CI artifact（run {run['id']}）")
                z = download(arts[0]["archive_download_url"], CACHE / f"{short}.zip", auth=True)
                want = Path(info["build"]).name      # artifact 裡兩個 APK 都有
                with zipfile.ZipFile(z) as zf:
                    name = next((n for n in zf.namelist() if Path(n).name == want), None)
                    if name:
                        dest.write_bytes(zf.read(name))
                z.unlink()
                if name:
                    return dest
                errors.append(f"CI artifact 裡沒有 {want}")
            else:
                errors.append("CI artifact 已過期")

    if source in ("auto", "local"):
        try:
            return build_local(branch, sha, dest, info["build"])
        except Exception as e:  # noqa: BLE001
            errors.append(f"本機編譯：{e}")

    raise SystemExit("取不到 APK：\n  - " + "\n  - ".join(errors))


def build_local(branch: str, sha: str, dest: Path, built: str = APPS["link"]["build"]) -> Path:
    """下載該 commit 的原始碼 zip，用 gradlew 在本機編譯。第一次會下載 Gradle、SDK、相依套件（約 1–2 GB）。"""
    src = BUILDS / sha[:7]
    if not (src / "gradlew").exists():
        log("下載原始碼")
        z = download(f"https://codeload.github.com/{REPO}/zip/{sha}", BUILDS / f"{sha[:7]}.zip")
        with zipfile.ZipFile(z) as zf:
            top = zf.namelist()[0].split("/")[0]
            zf.extractall(BUILDS)
        z.unlink()
        shutil.rmtree(src, ignore_errors=True)
        (BUILDS / top).rename(src)
    # AGP 會自動把缺的 platform / build-tools 裝到可寫入的 SDK 資料夾，只要授權檔存在
    lic = SDK / "licenses"
    if not lic.exists():
        lic.mkdir(parents=True)
        for f in Path("/usr/lib/android-sdk/licenses").glob("*"):
            shutil.copy(f, lic / f.name)
    (src / "local.properties").write_text(f"sdk.dir={SDK}\n")
    env = dict(os.environ, ANDROID_HOME=str(SDK), ANDROID_SDK_ROOT=str(SDK))
    log(f"本機編譯中（{src}），log 在 {src}/build.log")
    with open(src / "build.log", "w") as lf:
        p = subprocess.run(["bash", "gradlew", "--no-daemon", "assembleDebug"],
                           cwd=src, env=env, stdout=lf, stderr=subprocess.STDOUT)
    if p.returncode != 0:
        tail = (src / "build.log").read_text(errors="replace").splitlines()[-25:]
        raise RuntimeError("gradle 失敗：\n" + "\n".join(tail))
    dest.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy(src / built, dest)
    log(f"編譯完成：{dest}")
    return dest


# ---------- adb ----------

def adb(*args: str, check: bool = True, capture: bool = True, timeout: float | None = 60) -> str:
    p = subprocess.run(["adb", *args], capture_output=capture, text=True, timeout=timeout)
    if check and p.returncode != 0:
        raise SystemExit(f"adb {' '.join(args)} 失敗：{(p.stderr or p.stdout or '').strip()}")
    return (p.stdout or "") if capture else ""


def adb_bytes(*args: str) -> bytes:
    return subprocess.run(["adb", "exec-out", *args], capture_output=True, check=True, timeout=60).stdout


def need_device() -> None:
    state = subprocess.run(["adb", "get-state"], capture_output=True, text=True).stdout.strip()
    if state != "device":
        raise SystemExit("adb 沒連到 Kebbi（adb devices 看不到 device）。檢查 USB 線、Kebbi 是否開機、是否要再輸入 NUWA ADB 密碼。")


def apk_package(apk: Path) -> str:
    aapt = shutil.which("aapt") or "/usr/lib/android-sdk/build-tools/debian/aapt"
    try:
        out = subprocess.run([aapt, "dump", "badging", str(apk)], capture_output=True, text=True).stdout
        m = re.search(r"package: name='([^']+)'", out)
        if m:
            return m.group(1)
    except OSError:
        pass
    # 沒有 aapt：照檔名猜（CI 的檔名是 kebbi.apk / kebbi-solo.apk、solo-app-debug.apk）
    return APPS["solo" if "solo" in apk.name.lower() else "link"]["pkg"]


def install(apk: Path) -> str:
    need_device()
    pkg = apk_package(apk)
    log(f"安裝 {apk.name}（{pkg}）")
    out = adb("install", "-r", "-g", str(apk), check=False, timeout=300)
    if "Success" not in out:
        if "INSTALL_FAILED_UPDATE_INCOMPATIBLE" in out:
            log("簽名不同，先移除舊版再裝")
            adb("uninstall", pkg, check=False)
            out = adb("install", "-g", str(apk), check=False, timeout=300)
        if "Success" not in out:
            raise SystemExit("安裝失敗：" + out.strip())
    log("安裝成功")
    return pkg


def launch(pkg: str = DEFAULT_PKG) -> None:
    need_device()
    act = adb("shell", "cmd", "package", "resolve-activity", "--brief", pkg, check=False).strip().splitlines()
    comp = act[-1].strip() if act and "/" in act[-1] else None
    adb("logcat", "-c", check=False)
    if comp:
        adb("shell", "am", "start", "-n", comp)
        log(f"已啟動 {comp}")
    else:
        adb("shell", "monkey", "-p", pkg, "-c", "android.intent.category.LAUNCHER", "1")
        log(f"已啟動 {pkg}")


def stop(pkg: str = DEFAULT_PKG) -> None:
    adb("shell", "am", "force-stop", pkg)
    log(f"已停止 {pkg}")


def pid_of(pkg: str) -> str | None:
    out = adb("shell", "pidof", pkg, check=False).strip()
    return out.split()[0] if out else None


def logcat(seconds: float = 0, pkg: str | None = None, everything: bool = False) -> Path:
    pkg = pkg_of(pkg)
    need_device()
    if seconds:
        time.sleep(seconds)
    args = ["logcat", "-d", "-v", "time"]
    pid = None if everything else pid_of(pkg)
    if pid:
        args += ["--pid", pid]
    text = adb(*args, check=False)
    if not everything and not pid:
        # App 沒在跑（可能閃退）：抓錯誤和 crash
        text = adb("logcat", "-d", "-v", "time", "*:E", check=False)
        log(f"（{pkg} 沒在執行，改抓所有錯誤層級的 log）")
    OUT.mkdir(exist_ok=True)
    dest = OUT / f"logcat-{stamp()}.txt"
    dest.write_text(text)
    lines = text.splitlines()
    log("\n".join(l if len(l) < 200 else l[:200] + "…" for l in lines[-40:]))
    log(f"完整 log（{len(lines)} 行）：{dest}")
    return dest


def shot(dest: Path | None = None) -> Path:
    need_device()
    OUT.mkdir(exist_ok=True)
    dest = dest or OUT / f"screen-{stamp()}.png"
    dest.write_bytes(adb_bytes("screencap", "-p"))
    log(f"螢幕截圖：{dest}")
    return dest


def record(seconds: int, dest: Path | None = None) -> Path:
    need_device()
    seconds = max(1, min(int(seconds), 180))
    OUT.mkdir(exist_ok=True)
    dest = dest or OUT / f"screen-{stamp()}.mp4"
    remote = "/sdcard/kebbi_station.mp4"
    log(f"錄影 {seconds} 秒…")
    adb("shell", "screenrecord", "--time-limit", str(seconds), remote, timeout=seconds + 30)
    adb("pull", remote, str(dest))
    adb("shell", "rm", remote, check=False)
    log(f"螢幕錄影：{dest}")
    return dest


def cam(dest: Path | None = None, device: str = "/dev/video0") -> Path:
    sys.path[:0] = [str(HERE), str(HERE.parent / "kebbi_monitor")]
    from v4l2cam import V4L2Camera  # noqa: PLC0415
    OUT.mkdir(exist_ok=True)
    dest = dest or OUT / f"cam-{stamp()}.jpg"
    c = V4L2Camera(device, 640, 480)
    try:
        c.read(timeout=15)        # C270 第一幀要等好幾秒
        for _ in range(5):        # 丟掉前幾幀，讓自動曝光穩定
            c.read()
        dest.write_bytes(c.read())
    finally:
        c.close()
    log(f"webcam 照片：{dest}")
    return dest


def kebbi_clock() -> tuple[float, float] | None:
    """(Kebbi 開機後毫秒數 − 這台電腦 time.monotonic() 毫秒數, 來回毫秒)。取來回最快的一次。

    Kebbi App 的事件時間（SystemClock.elapsedRealtime）和 /proc/uptime 同一個時鐘，
    所以電腦時間 + 這個差值 = App 事件的時間。/proc/uptime 只到 10 ms。"""
    try:
        if subprocess.run(["adb", "get-state"], capture_output=True, text=True).stdout.strip() != "device":
            return None
    except OSError:          # 沒裝 adb
        return None
    best = None
    for _ in range(8):
        a = time.monotonic() * 1000
        out = adb("shell", "cat", "/proc/uptime", check=False)
        b = time.monotonic() * 1000
        try:
            up = float(out.split()[0]) * 1000
        except (IndexError, ValueError):
            continue
        if best is None or b - a < best[1]:
            best = (up - (a + b) / 2, b - a)
    return best


def camrec(seconds: float, screen: bool = False, device: str = "/dev/video0") -> Path:
    """webcam 錄影存成 AVI，每一幀的時間另存 frames.csv（電腦時鐘與 Kebbi 時鐘），拿來對 App 的事件時間。

    screen=True 時同時用 screenrecord 錄 Kebbi 螢幕。screenrecord 的檔案沒有開機時間，
    只記下開始錄的大概時間（誤差數百毫秒），要精確對時請看 webcam 拍到的螢幕。"""
    sys.path[:0] = [str(HERE), str(HERE.parent / "kebbi_monitor")]
    from avi import MjpegAvi  # noqa: PLC0415
    from v4l2cam import V4L2Camera  # noqa: PLC0415
    seconds = max(1.0, min(float(seconds), 600.0))
    folder = OUT / f"camrec-{stamp()}"
    folder.mkdir(parents=True)
    clock = kebbi_clock()
    if clock:
        log(f"Kebbi 時鐘差 {clock[0]:.0f} ms（來回 {clock[1]:.0f} ms）")
    else:
        log("沒連到 Kebbi，frames.csv 只有電腦時間")
    c = V4L2Camera(device, 640, 480, fps=30)
    rec = None
    remote = "/sdcard/kebbi_station_camrec.mp4"
    info: dict = {"seconds": seconds, "device": device, "clockOffsetMs": clock and round(clock[0], 1),
                  "clockRoundTripMs": clock and round(clock[1], 1)}
    rows = []
    kernel_times = 0
    try:
        c.read(timeout=15)            # C270 第一幀要等好幾秒
        for _ in range(5):            # 讓自動曝光穩定
            c.read()
        if screen:
            need_device()
            info["screenStartPcMs"] = round(time.monotonic() * 1000, 1)
            rec = subprocess.Popen(["adb", "shell", "screenrecord", "--time-limit", str(round(seconds) + 1), remote],
                                   stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        log(f"錄 {seconds:g} 秒…")
        with MjpegAvi(folder / "cam.avi", c.width, c.height) as avi:
            t0 = time.monotonic()
            while time.monotonic() - t0 < seconds:
                jpeg, t, kernel = c.read_timed()
                avi.add(jpeg)
                kernel_times += kernel
                rows.append(t * 1000)
            if len(rows) > 1:
                avi.fps = (len(rows) - 1) / ((rows[-1] - rows[0]) / 1000)
    finally:
        c.close()
    after = kebbi_clock() if clock else None
    if after:
        info["clockDriftMs"] = round(after[0] - clock[0], 1)
    with open(folder / "frames.csv", "w") as f:
        f.write("frame,pc_ms,kebbi_ms,from_start_ms\n")
        for i, t in enumerate(rows):
            k = f"{t + clock[0]:.1f}" if clock else ""
            f.write(f"{i},{t:.1f},{k},{t - rows[0]:.1f}\n")
    fps = (len(rows) - 1) / ((rows[-1] - rows[0]) / 1000) if len(rows) > 1 else 0
    info.update(frames=len(rows), fps=round(fps, 1), driverTimestamps=kernel_times == len(rows),
                firstFramePcMs=round(rows[0], 1) if rows else None)
    if rec:
        rec.wait(timeout=60)
        adb("pull", remote, str(folder / "screen.mp4"), check=False)
        adb("shell", "rm", remote, check=False)
    (folder / "info.json").write_text(json.dumps(info, ensure_ascii=False, indent=1))
    log(f"{len(rows)} 幀、平均 {fps:.1f} fps、"
        f"{'時間來自驅動程式' if kernel_times == len(rows) else '部分時間是取到幀的當下（會晚一點）'}：{folder}")
    return folder


def watch(seconds: float, interval: float = 1.0) -> Path:
    """定時同時拍 Kebbi 螢幕和 webcam（看臉部表情 + 馬達動作），檔名帶毫秒時間方便對時。"""
    sys.path[:0] = [str(HERE), str(HERE.parent / "kebbi_monitor")]
    from v4l2cam import V4L2Camera  # noqa: PLC0415
    need_device()
    folder = OUT / f"watch-{stamp()}"
    folder.mkdir(parents=True)
    c = None
    try:
        c = V4L2Camera("/dev/video0", 640, 480)
        c.read(timeout=15)
    except (OSError, TimeoutError) as e:
        log(f"webcam 開不了（{e}），只拍螢幕")
    t0 = time.time()
    n = 0
    try:
        while time.time() - t0 < seconds:
            t = time.time() - t0
            if c:
                (folder / f"{t:08.3f}-cam.jpg").write_bytes(c.read())
            (folder / f"{t:08.3f}-screen.png").write_bytes(adb_bytes("screencap", "-p"))
            n += 1
            time.sleep(max(0, interval - (time.time() - t0 - t)))
    finally:
        if c:
            c.close()
    log(f"拍了 {n} 組：{folder}")
    return folder


def status() -> None:
    devs = adb("devices", "-l", check=False)
    log(devs.strip())
    if subprocess.run(["adb", "get-state"], capture_output=True, text=True).stdout.strip() != "device":
        log("⚠ 沒連到 Kebbi")
        return
    bat = adb("shell", "dumpsys", "battery", check=False)
    lvl = re.search(r"level: (\d+)", bat)
    plug = re.search(r"AC powered: (\w+)", bat)
    log(f"電量：{lvl.group(1) if lvl else '?'}%（AC 供電：{plug.group(1) if plug else '?'}）")
    act = adb("shell", "dumpsys", "activity", "activities", check=False)
    m = re.search(r"(?:mResumedActivity|ResumedActivity).*?\{[^ ]+ [^ ]+ ([^ }]+)", act)
    log(f"前景畫面：{m.group(1) if m else '?'}")
    for app, info in APPS.items():
        pkg = info["pkg"]
        pk = adb("shell", "dumpsys", "package", pkg, check=False)
        v = re.search(r"versionName=(\S+)", pk)
        u = re.search(r"lastUpdateTime=([^\n]+)", pk)
        if v:
            pid = pid_of(pkg)
            log(f"{app}（{pkg}）：版本 {v.group(1)}，最後安裝 {u.group(1).strip() if u else '?'}，"
                f"{'執行中 pid ' + pid if pid else '沒在執行'}")
        else:
            log(f"{app}（{pkg}）還沒裝")
    meta = CACHE / "last_deploy.json"
    if meta.exists():
        log(f"上次 deploy：{meta.read_text().strip()}")


def list_branches() -> None:
    try:
        runs = gh("/actions/runs?per_page=100")["workflow_runs"]
    except Exception:  # noqa: BLE001
        runs = []
    for b in branches():
        sha = b["commit"]["sha"]
        run = next((r for r in runs if r["head_branch"] == b["name"] and r["head_sha"] == sha
                    and r["event"] == "push"), None)
        ci = f"CI {run['conclusion'] or run['status']}" if run else "沒有 CI"
        notes = []
        if list(CACHE.glob(f"{safe(b['name'])}-{sha[:7]}*.apk")):
            notes.append("已快取")
        tag = release_tag(b["name"])
        # 推送成功的那次 CI 就會發佈到這個分支的 release
        if tag and run and run["conclusion"] == "success":
            notes.append(f"release {tag} 可直接下載")
        log(f"{b['name']:40s} {sha[:7]}  {ci:14s} {' '.join(notes)}")


def deploy(branch_or_apk: str, source: str = "auto", wait: float = 8, app: str = "link") -> None:
    p = Path(branch_or_apk)
    apk = p if p.suffix == ".apk" and p.exists() else get_apk(branch_or_apk, source, app)
    pkg = install(apk)
    # 兩個 App 都會控制馬達與臉，同時開著會互搶，所以停掉另一個
    for other in APPS.values():
        if other["pkg"] != pkg and pid_of(other["pkg"]):
            stop(other["pkg"])
    launch(pkg)
    log(f"等 {wait:g} 秒讓 App 起來…")
    time.sleep(wait)
    logcat(0, pkg)
    shot()
    (CACHE / "last_deploy.json").write_text(json.dumps(
        {"target": branch_or_apk, "apk": apk.name, "pkg": pkg, "time": time.strftime("%Y-%m-%d %H:%M:%S")},
        ensure_ascii=False))


def main(argv: list[str]) -> None:
    if not argv or argv[0] in ("-h", "--help", "help"):
        print(__doc__)
        return
    cmd, rest = argv[0], argv[1:]
    opt = {a.split("=", 1)[0]: (a.split("=", 1) + [""])[1] for a in rest if a.startswith("--")}
    pos = [a for a in rest if not a.startswith("--")]
    src = opt.get("--source", "auto")
    app = opt.get("--app") or "link"
    app_info(app)
    if cmd == "branches":
        list_branches()
    elif cmd == "get":
        print(get_apk(pos[0], src, app))
    elif cmd == "deploy":
        deploy(pos[0], src, float(opt.get("--wait") or 8), app)
    elif cmd == "install":
        p = Path(pos[0])
        install(p if p.exists() else get_apk(pos[0], src, app))
    elif cmd == "launch":
        launch(pkg_of(pos[0] if pos else opt.get("--app")))
    elif cmd == "stop":
        stop(pkg_of(pos[0] if pos else opt.get("--app")))
    elif cmd == "status":
        status()
    elif cmd == "shot":
        shot(Path(pos[0]) if pos else None)
    elif cmd == "record":
        record(int(pos[0]) if pos else 10, Path(pos[1]) if len(pos) > 1 else None)
    elif cmd == "cam":
        cam(Path(pos[0]) if pos else None)
    elif cmd == "camrec":
        camrec(float(pos[0]) if pos else 10, "--screen" in opt, opt.get("--device") or "/dev/video0")
    elif cmd == "watch":
        watch(float(pos[0]) if pos else 10, float(pos[1]) if len(pos) > 1 else 1.0)
    elif cmd == "logcat":
        logcat(float(pos[0]) if pos else 0, opt.get("--pkg") or opt.get("--app"), "--all" in opt)
    elif cmd == "adb":
        sys.exit(subprocess.call(["adb", *rest]))
    else:
        raise SystemExit(f"不認得的指令：{cmd}\n{__doc__}")


if __name__ == "__main__":
    main(sys.argv[1:])
