"""舞步定義（人工編排的來源檔）。改完後執行 build_library.py 重新產生動作庫。

手臂姿勢 = (肩Z, 肩Y, 肩X, 肘)，頭 = (上下, 左右)，都是馬達角度（度）：
  肩Z 負值往胸前內收；肩Y 負值往前往上抬（-90 水平、-180 朝天）；肩X 往外張；肘 負值彎曲
  頭上下 正值低頭；頭左右 正值轉向機器人自己的左邊

key = (拍, 左臂, 右臂, 頭)：手臂要在「那一拍」到位，重音才會落在拍子上。
最後一個 key 的拍數 = 舞步長度，姿勢要和第 0 拍相同，才能循環播放。
"""

# ---- 手臂姿勢 ----
DOWN = (0, 0, 5, 0)
RELAX = (0, -10, 8, -20)
T = (0, 0, 72, 0)
W = (0, -90, 70, -80)
W_OPEN = (0, -90, 70, -35)
V = (0, -170, 30, 0)
FRONT = (0, -90, 5, 0)
READY = (0, -45, 15, -80)
PUNCH = (-15, -95, 5, 0)
HUG = (-60, -70, 5, -60)
HUG_OPEN = (0, -70, 50, -30)
CHEEK = (-30, -100, 10, -80)
DIAG_UP = (0, -140, 45, 0)
DIAG_DOWN = (0, 15, 40, 0)
ELBOW_OUT = (0, -20, 65, -80)
ELBOW_IN = (0, -20, 25, -80)
SWING_F = (0, -40, 8, -20)
SWING_B = (0, 20, 8, -20)
MARCH_F = (0, -55, 8, -75)
MARCH_B = (0, 10, 12, -75)
ROBOT_UP = (0, -80, 60, -80)
ROBOT_DOWN = (0, -10, 60, -80)
TWIST_IN = (-45, -60, 10, -65)
TWIST_OUT = (0, -60, 25, -65)
DAB_BENT = (-45, -105, 15, -75)
BACK = (0, 22, 15, 0)

C = (0, 0)              # 頭：正面


def move(id, zh, category, energy, keys, mirror=False, face=None):
    return dict(id=id, zh=zh, category=category, energy=energy, keys=keys, mirror=mirror, face=face)


MOVES = [
    # ---- 律動（低能量，可以一直接下去）----
    move("groove", "律動待機", "律動", 1, [
        (0, RELAX, RELAX, C), (1, SWING_F, RELAX, (8, 0)), (2, RELAX, RELAX, C),
        (3, RELAX, SWING_F, (8, 0)), (4, RELAX, RELAX, C)]),
    move("head_nod", "點頭打拍", "頭部", 1, [
        (0, RELAX, RELAX, (-4, 0)), (1, RELAX, RELAX, (12, 0)), (2, RELAX, RELAX, (-4, 0))]),
    move("head_shake", "左右搖頭", "頭部", 1, [
        (0, RELAX, RELAX, C), (1, RELAX, RELAX, (0, 22)), (3, RELAX, RELAX, (0, -22)), (4, RELAX, RELAX, C)]),
    move("look_around", "左右張望", "頭部", 1, [
        (0, RELAX, RELAX, C), (2, CHEEK, RELAX, (-6, 25)), (4, RELAX, RELAX, C),
        (6, RELAX, CHEEK, (-6, -25)), (8, RELAX, RELAX, C)]),
    move("arm_swing", "前後擺手", "律動", 1, [
        (0, SWING_F, SWING_B, (4, 6)), (1, SWING_B, SWING_F, (4, -6)), (2, SWING_F, SWING_B, (4, 6))]),
    move("march", "踏步擺臂", "律動", 2, [
        (0, MARCH_F, MARCH_B, (0, 8)), (1, MARCH_B, MARCH_F, (0, -8)), (2, MARCH_F, MARCH_B, (0, 8))]),
    # ---- 雙手 ----
    move("wave_both", "雙手揮手", "雙手", 2, [
        (0, W, W, (0, 10)), (1, W_OPEN, W_OPEN, (0, -10)), (2, W, W, (0, 10))], face="happy"),
    move("pump_up", "雙手上推", "雙手", 3, [
        (0, W, W, (6, 0)), (2, V, V, (-10, 0)), (4, W, W, (6, 0))], face="happy"),
    move("side_open", "雙手側展", "雙手", 2, [
        (0, RELAX, RELAX, (6, 0)), (2, T, T, (-6, 0)), (4, RELAX, RELAX, (6, 0))]),
    move("clap_front", "胸前開合", "雙手", 2, [
        (0, HUG, HUG, (6, 0)), (1, HUG_OPEN, HUG_OPEN, C), (2, HUG, HUG, (6, 0))]),
    move("hug", "抱抱", "表情", 1, [
        (0, RELAX, RELAX, C), (2, HUG_OPEN, HUG_OPEN, (-6, 0)), (4, HUG, HUG, (8, 10)),
        (6, HUG, HUG, (8, -10)), (8, RELAX, RELAX, C)], face="happy"),
    move("cheer", "歡呼", "雙手", 3, [
        (0, V, V, (-10, 12)), (1, DIAG_UP, DIAG_UP, (-10, -12)), (2, V, V, (-10, 12))], face="happy"),
    move("flap", "拍翅膀", "雙手", 2, [
        (0, ELBOW_IN, ELBOW_IN, (6, 0)), (1, ELBOW_OUT, ELBOW_OUT, (-4, 0)), (2, ELBOW_IN, ELBOW_IN, (6, 0))]),
    move("front_push", "往前推", "雙手", 2, [
        (0, READY, READY, C), (1, PUNCH, PUNCH, (6, 0)), (2, READY, READY, C)]),
    move("shy", "害羞摸臉", "表情", 1, [
        (0, RELAX, RELAX, C), (2, CHEEK, CHEEK, (12, 12)), (4, CHEEK, CHEEK, (12, -12)), (6, RELAX, RELAX, C)],
         face="happy"),
    # ---- 左右不對稱（mirror=True 會自動多一份鏡像）----
    move("wave_hi", "單手打招呼", "單手", 1, [
        (0, W, RELAX, (0, 12)), (1, W_OPEN, RELAX, (0, 4)), (2, W, RELAX, (0, 12))], mirror=True, face="happy"),
    move("disco", "迪斯可指天", "單手", 3, [
        (0, DIAG_UP, DIAG_DOWN, (-10, 18)), (2, READY, DIAG_DOWN, (6, 0)), (4, DIAG_UP, DIAG_DOWN, (-10, 18))],
         mirror=True),
    move("side_to_side", "左右擺向", "單手", 2, [
        (0, T, HUG, (0, 24)), (2, HUG, T, (0, -24)), (4, T, HUG, (0, 24))]),
    move("punch_alt", "交替出拳", "單手", 3, [
        (0, PUNCH, READY, (4, -8)), (1, READY, PUNCH, (4, 8)), (2, PUNCH, READY, (4, -8))], face="angry"),
    move("robot", "機械舞", "單手", 2, [
        (0, ROBOT_UP, ROBOT_DOWN, (0, 22)), (1, ROBOT_UP, ROBOT_DOWN, (0, 22)),
        (2, ROBOT_DOWN, ROBOT_UP, (0, -22)), (3, ROBOT_DOWN, ROBOT_UP, (0, -22)),
        (4, ROBOT_UP, ROBOT_DOWN, (0, 22))]),
    move("twist", "扭扭", "律動", 2, [
        (0, TWIST_IN, TWIST_OUT, (4, -14)), (1, TWIST_OUT, TWIST_IN, (4, 14)), (2, TWIST_IN, TWIST_OUT, (4, -14))]),
    move("arm_wave", "波浪手", "單手", 2, [
        (0, T, T, C), (1, (0, -60, 72, -40), T, (0, 18)), (2, T, T, C),
        (3, T, (0, -60, 72, -40), (0, -18)), (4, T, T, C)]),
    move("dab", "側身帥氣", "定格", 3, [
        (0, READY, READY, C), (2, DIAG_UP, DAB_BENT, (12, -20)), (4, DIAG_UP, DAB_BENT, (12, -20)),
        (6, READY, READY, C)], mirror=True),
    move("star", "單手指天定格", "定格", 2, [
        (0, RELAX, RELAX, C), (2, V, DIAG_DOWN, (-12, 15)), (4, V, DIAG_DOWN, (-12, 15)), (6, RELAX, RELAX, C)],
         mirror=True),
    move("bow", "鞠躬謝幕", "收尾", 1, [
        (0, RELAX, RELAX, C), (2, BACK, BACK, (15, 0)), (4, BACK, BACK, (15, 0)), (6, DOWN, DOWN, C)]),
]
