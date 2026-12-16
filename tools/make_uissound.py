"""生成遥控器按键音（一次性脚本，产物已放进 res/raw）。

设计目标：电视 3 米外能听见「按到了」，但绝不能抢内容的声音。
- 移动：35ms 的木质轻响，900Hz 主音 + 1400Hz 泛音，指数衰减
- 确认：150ms 的小铃铛，1046Hz + 2093Hz，衰减更慢
"""
import math
import struct
import wave
import os

SR = 44100
OUT = r"D:\aaa\DpadTV\app\src\main\res\raw"
os.makedirs(OUT, exist_ok=True)


def render(path, dur, partials, tau, peak):
    n = int(SR * dur)
    frames = bytearray()
    for i in range(n):
        t = i / SR
        # 2ms 淡入，避免开头爆音
        attack = min(1.0, t / 0.002)
        env = attack * math.exp(-t / tau)
        s = 0.0
        for freq, amp in partials:
            s += amp * math.sin(2 * math.pi * freq * t)
        v = int(max(-1.0, min(1.0, s * env * peak)) * 32767)
        frames += struct.pack("<h", v)
    with wave.open(path, "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(SR)
        w.writeframes(bytes(frames))


render(os.path.join(OUT, "ui_move.wav"), 0.035,
       [(900, 1.0), (1400, 0.35)], 0.009, 0.30)
render(os.path.join(OUT, "ui_ok.wav"), 0.150,
       [(1046.5, 1.0), (2093.0, 0.30)], 0.045, 0.40)
print("ok")