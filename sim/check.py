#!/usr/bin/env python3
"""Smoke check of the headless simulator: Pip follows the finger and the tilt, stays inside the round screen,
and every reaction fires from its real input path (touch, accelerometer, buttons).
Usage: python3 sim/check.py [path/to/pipsim]"""
import os, re, subprocess, sys, tempfile, wave
from PIL import Image

sim = sys.argv[1] if len(sys.argv) > 1 else "build/pipsim"
tmp = tempfile.mkdtemp()

def run(events, secs=1.5, name="x", fps=30, wav=None):
    path = os.path.join(tmp, name + ".png")
    out = subprocess.run([sim, "--out", path, "--secs", str(secs), "--fps", str(fps), "--events", events,
                          *(["--wav", wav] if wav else [])],
                         check=True, capture_output=True, text=True).stdout
    status = dict(re.findall(r"(\w+)=(\S*)", "\n".join(out.splitlines()[-2:])))
    # brightness = the strongest channel, so tinted eyes (red rage, green envy) still count as eyes
    rgb = Image.open(path).convert("RGB")
    r, g, b = rgb.split()
    from PIL import ImageChops
    return ImageChops.lighter(ImageChops.lighter(r, g), b), status

def pupils(img):
    """centroid of the dark-grey pupil pixels (#1C1C1C), which is where Pip is looking"""
    g = lambda x, y: 15 < img.getpixel((x, y)) < 45
    # solid patches only: the antialiased rims of the white eyes pass through the same greys for a pixel or two
    inside = lambda x, y: (x - 233) ** 2 + (y - 233) ** 2 < 225 ** 2  # the bezel around the glass is grey too
    pts = [(x, y) for y in range(3, 463, 2) for x in range(3, 463, 2) if inside(x, y) and all(g(x + dx, y + dy) for dx, dy in
           ((0, 0), (3, 0), (-3, 0), (0, 3), (0, -3)))]
    return sum(p[0] for p in pts) / len(pts), sum(p[1] for p in pts) / len(pts)

def eyes(img):
    """centroid x/y of bright pixels and the farthest one from the screen center"""
    pts = [(x, y) for y in range(0, 466, 2) for x in range(0, 466, 2) if img.getpixel((x, y)) > 128]
    if not pts: return 0, 0, 0
    far = max(((x + 0.5 - 233) ** 2 + (y + 0.5 - 233) ** 2) ** 0.5 for x, y in pts)
    return sum(p[0] for p in pts) / len(pts), sum(p[1] for p in pts) / len(pts), far

def check(name, cond, info):
    print(("ok  " if cond else "FAIL") + "  " + name + ("" if cond else f"  {info}"))
    return cond

ok = True
r = subprocess.run([os.path.join(os.path.dirname(sim), "face_test")], capture_output=True, text=True)
ok &= check("renderer: no clipped or shaved eyes (face_test)", r.returncode == 0, r.stderr.strip())
imgs = {n: run(e, name=n)[0] for n, e in [("left", "0:k5 0.1:d20,233"), ("right", "0:k5 0.1:d446,233"), ("up", "0:k5 0.1:d233,20")]}
left, right, up = (eyes(imgs[n]) for n in ("left", "right", "up"))
pl, pr, pu = (pupils(imgs[n]) for n in ("left", "right", "up"))
ok &= check("looks at the finger", pl[0] < 213 < 253 < pr[0] and pu[1] < 213, (pl, pr, pu))
ok &= check("stays inside the screen", all(e[2] < 231 for e in (left, right, up)), (left, right, up))

# tilt the right side down: accelerometer x goes negative, eyes slide right
still, _ = run("0:a0,1,0", 1.5, "still")
tilted, _ = run("0:a0,1,0 0.5:a-0.5,0.87,0", 1.5, "tilted")
ok &= check("tilt moves the gaze downhill", pupils(tilted)[0] > pupils(still)[0] + 15, (pupils(still), pupils(tilted)))
eco_still, _ = run("0:E1 0:a0,1,0", 1.5, "eco_still")
eco_tilted, _ = run("0:E1 0:a0,1,0 0.5:a-0.5,0.87,0", 1.5, "eco_tilted")
ok &= check("energy saving: the eyes ignore the tilt", abs(pupils(eco_tilted)[0] - pupils(eco_still)[0]) < 5, (pupils(eco_still), pupils(eco_tilted)))
_, st = run("0:E1 0.1:V35 0.5:Q", 1.5)
ok &= check("energy saving: no listening, blowing does nothing", st["reaction"] != "blown" and st["mic"] == "0" and st["eco"] == "1", st)
_, st = run("0.1:V35", 0.5)
ok &= check("without it the mic is wanted", st["mic"] == "1" and st["eco"] == "0", st)
for event in ("P", "oqr", "obadge", "otimer", "orecorder", "omaze", "Z", "L1", "L2 0.4:C1"):
    _, st = run("0:V35 0.2:" + event + " 0.6:Q", 1.5)
    ok &= check("mic off outside Pip's face " + event, st["mic"] == "0" and st["reaction"] != "blown", st)
_, st = run("0:V35 0.2:P 0.8:B 1.3:Q", 2.4)
ok &= check("mic resumes on the face", st["mic"] == "1" and st["reaction"] == "blown", st)

for mode, display in ((0, "1"), (1, "0"), (2, "0")):
    _, st = run(f"0:E{mode} 0:z15 0:W0.6", 18)
    ok &= check(f"motion and idle timeout, mode {mode}", st["display"] == display and
                (mode == 2 or int(st["steps"]) >= 30), st)
_, st = run("0:E2 0:z0 8:P", 14)
ok &= check("maximum: a button resets the short timeout and screen dims", st["level"] == "25", st)
_, st = run("0:E2 0:z0 11:P 11.2:a1,0,0 11.5:d233,235 11.58:u", 12)
ok &= check("maximum overrides never, locks pickup and single taps", st["level"] == "0" and st["mic"] == "0", st)
_, st = run("0:E2 0:z0 11:d233,235 11.08:u 11.2:d233,235 11.28:u 11.4:d233,235 11.48:u", 12)
ok &= check("maximum wakes with three taps", st["display"] == "1" and st["maxsave"] == "1", st)
_, st = run("0:E2 11:d233,235 11.1:u 11.4:d233,235 11.5:u 11.8:d233,235 11.9:u", 12.5)
ok &= check("maximum tolerates three short taps in 900 ms", st["display"] == "1", st)
_, st = run("0:z0 0:E2 11:E0", 25)
ok &= check("leaving maximum restores the user's timer and microphone", st["display"] == "1" and st["mic"] == "1", st)
for theme, y in ((1, 287), (3, 312)):
    _, st = run(f"0:H{theme} 0.1:ostyle 0.6:d233,{y} 0.68:u 1:d233,{y} 1.08:u", 1.4)
    ok &= check(f"maximum selectable in settings, theme {theme}", st["maxsave"] == "1", st)
for app in ("badge", "qr", "camera", "timer", "stopwatch"):
    _, st = run(f"0:E2 0.2:o{app}", 12)
    ok &= check(f"maximum sleeps in {app}", st["level"] == "0", st)
    _, st = run(f"0:E1 0:z5 0.2:o{app}", 6)
    ok &= check(f"eco idle policy in {app}", st["level"] == ("0" if app in ("timer", "stopwatch") else "25"), st)
_, st = run("0:E2 0.01:H0 0.2:otimer 0.4:d62,320 0.5:m85,350 0.6:m100,372 0.7:u 0.9:d179,325 0.95:u", 64)
ok &= check("maximum wakes for timer expiry", st["display"] == "1" and st["reaction"] == "time's", st)

_, st = run("0.3:S 1.3:S", 1.6)
ok &= check("shake -> dizzy", st["mood"] == "dizzy", st)
_, st = run("0.2:a0,0,-1", 2.0)
ok &= check("face down -> asleep", st["mood"] == "asleep" and st["face_down"] == "1", st)
_, st = run("0.2:a0,0,-1 1.6:a0,1,0", 2.0)
ok &= check("turned back up -> surprised", st["mood"] == "surprised", st)
img, st = run("0.2:a0,0,-1", 3.0)
ok &= check("face down a second asleep -> the screen goes dark", st["display"] == "0" and eyes(img)[2] == 0, st)
img, st = run("0.2:a0,0,-1 2.6:a0,1,0", 3.0)
ok &= check("turned over -> the screen is back", st["display"] == "1" and eyes(img)[2] > 0, st)
_, st = run("0.2:a0,0,-1 2.6:P", 3.0)
ok &= check("a button wakes the dark screen and does nothing else", st["display"] == "1" and st["screen"] == "pip", st)
_, st = run("0.2:a0,0,-1 2.6:P", 8.5)
ok &= check("still face down: dark again 5 s later", st["display"] == "0", st)
_, st = run("0.2:W", 5.2)
ok &= check("walking counts steps (1.8/s for 5s)", 7 <= int(st["steps"]) <= 10, st)
_, st = run("0.1:V35 0.5:Q", 1.5)
ok &= check("blowing on the mic -> he screws his eyes up", st["reaction"] == "blown", st)
_, st = run("0.1:V85", 1.5)
ok &= check("a loud room is not breath", st["reaction"] != "blown", st)
_, st = run("0.1:J7", 1.0)
ok &= check("battery under 10% -> tired", st["mood"] == "tired", st)
_, st = run("0.1:J50 0.4:J50+", 1.0)
ok &= check("plugged in -> happy (dinner)", st["reaction"] == "charging", st)
_, st = run("0.2:W0.6", 5.2)
ok &= check("a hard walk, keys swinging, still counts (and is not a shake)", 7 <= int(st["steps"]) <= 10 and st["mood"] != "dizzy", st)
_, st = run("0.2:d233,233 0.25:u 0.5:d233,233 0.55:u 0.8:d233,233 0.85:u", 1.0)
ok &= check("three pokes -> fed up (angry)", st["reaction"] == "fed" and st["mood"] == "angry", st)
_, st = run("0.2:d233,233 0.25:u", 0.4)
ok &= check("one poke -> ouch", st["mood"] == "ouch", st)
stroke = " ".join(f"{0.2 + i * 0.05:.2f}:m{150 if i % 8 < 4 else 320},233" for i in range(70))
_, st = run("0.15:d150,233 " + stroke, 1.5)
ok &= check("stroke -> pet (happy)", st["mood"] == "happy", st)
_, st = run("0.15:d150,233 " + stroke, 3.8)
ok &= check("long stroke -> love", st["mood"] == "love", st)
for secs, attention, fun in ((1.5, 0, 0), (3.8, 0.10, 0.05), (5.0, 0.10, 0.05)):
    _, before = run("0.05:T2", secs)
    _, after = run("0.05:T2 0.15:d150,233 " + stroke, secs)
    gains = tuple(round(float(after[key]) - float(before[key]), 2) for key in ("love", "fun"))
    ok &= check(f"stroke ({secs}s): attention and fun gained once with the hearts", gains == (attention, fun), gains)
_, st = run("0.2:km", 2.0)
ok &= check("meet ends in like or dislike", st["reaction"] in ("likes", "dislikes", "shy", "wary"), st)
# the pet behind the face
r = subprocess.run([os.path.join(os.path.dirname(sim), "pet_test")], capture_output=True, text=True)
ok &= check("pet logic over simulated days (pet_test)", r.returncode == 0, r.stderr.strip())
_, st = run("0.2:T8 0.5:F", 1.0)
ok &= check("feeding a hungry pet -> yum", st["reaction"] == "yum", st)
_, st = run("0.3:F", 0.8)
ok &= check("feeding a full pet -> too full", st["reaction"] == "too" and st["mood"] == "nauseous", st)
run("0.05:Krare_chance=0 0.2:T20", 1.4, "hungry")
run("0.05:Krare_chance=0 0.2:T20 0.5:F", 1.4, "fed")
for name, expected in (("hungry", True), ("fed", False)):
    rgb = Image.open(os.path.join(tmp, name + ".png")).convert("RGB")
    halves = (rgb.crop((0, 0, 233, 466)), rgb.crop((233, 0, 466, 466)))
    red = [sum(r > 160 and g < 95 and b < 125 for r, g, b in half.getdata()) for half in halves]
    ok &= check(f"{name}: apples in both eyes = {expected}", all((n > 80) == expected for n in red), red)
drowsy, _ = run("0.1:nsleepy", 0.8)
reopened, _ = run("0.1:nsleepy", 1.6)
ok &= check("drowsy eyes close slowly and reopen",
            4 * sum(drowsy.histogram()[160:]) < sum(reopened.histogram()[160:]), None)
_, st = run("0.2:T13", 1.0)
ok &= check("01:00 -> asleep on its own", st["mood"] == "asleep" and st["asleep"] == "1", st)
def sleep_z(secs):
    run("0.2:T13", secs, "sleep-z")
    rgb = Image.open(os.path.join(tmp, "sleep-z.png")).convert("RGB")
    rows = []
    for y in range(70, 220):
        for x in range(235, 350):
            r, _, b = rgb.getpixel((x, y))
            if b > 100 and b > r + 30:
                rows.append(y)
    return sum(rows) / len(rows) if rows else None

z_low, z_high = sleep_z(1.0), sleep_z(1.5)
ok &= check("a blue Z rises after the eyes shut", z_low is not None and z_high is not None and z_low > z_high + 15,
            (z_low, z_high))
_, st = run("0.2:T13 0.6:d233,233 0.65:u", 1.0)
ok &= check("poke at night wakes him up", st["reaction"] == "woken" and st["asleep"] == "0", st)
_, st = run("0.2:T21", 1.0)
ok &= check("a day of neglect shows in the mood", st["mood"] in ("angry", "furious", "annoyed", "belligerent", "lonely", "despondent", "hurt", "sad",
                                                                  "bored", "cynical", "gloomy", "nervous", "sick"), st)
_, st = run("0.2:nrage 0.4:A", 1.0)
ok &= check("A returns to the automatic mood", st["auto"] == "1" and st["mood"] != "rage", st)

# the mood tree: every branch from its real input. `why` is kind.which (ui/pet.h): 1 rare card, 2 body, 3 aftertaste,
# 4 need, 5 night, 6 situation, 7 palette. K<knob>=<v> sets a knob of the tree, as the debug page does.
def pokes(n, t=0.2):
    return " ".join(f"{t + i * 0.25:.2f}:d233,233 {t + i * 0.25 + 0.05:.2f}:u" for i in range(n))
_, st = run(pokes(6), 1.9)
ok &= check("poked on: the second fed-up is furious", st["reaction"] == "fed" and st["mood"] == "furious", st)
_, st = run(pokes(12), 3.4)
ok &= check("poked on and on: swearing", st["reaction"] == "fed" and st["mood"] == "swearing", st)
_, st = run(pokes(3), 5.0)
ok &= check("fed up wears off as a minute of annoyed (aftertaste)", st["mood"] == "annoyed" and st["why"] == "3.7", st)
_, st = run("0.05:Kmeet_like=200 0.06:Kmeet_shy=1 0.2:km", 2.0)
ok &= check("meet: liked, shy", st["reaction"] == "shy" and st["mood"] == "shy", st)
_, st = run("0.05:Kmeet_like=200 0.06:Kmeet_shy=0 0.2:km", 2.0)
ok &= check("meet: liked -> love", st["reaction"] == "likes" and st["mood"] == "love", st)
_, st = run("0.05:Kmeet_like=-100 0.06:Kmeet_wary=1 0.2:km", 2.0)
ok &= check("meet: disliked, wary -> suspicious", st["reaction"] == "wary" and st["mood"] == "suspicious", st)
_, st = run("0.05:Kmeet_like=-100 0.06:Kmeet_wary=0 0.2:km", 2.0)
ok &= check("meet: disliked -> angry", st["reaction"] == "dislikes" and st["mood"] == "angry", st)
_, st = run("0.05:Kmeet_like=-100 " + pokes(3) + " 1.2:km", 3.0)
ok &= check("meet while annoyed: disliked -> belligerent", st["mood"] == "belligerent", st)
_, st = run("0.1:V35 2.5:V95 2.9:V35", 3.2)
ok &= check("a bang (95 dB over a quiet room) -> shocked", st["reaction"] == "bang" and st["mood"] == "shocked", st)
_, st = run("0.1:V40 2.5:V80 2.9:V40", 3.2)
ok &= check("a smaller bang (80 dB) -> afraid", st["reaction"] == "bang" and st["mood"] == "afraid", st)
_, st = run("0.1:V35 2.5:V95 2.9:V35", 6.0)
ok &= check("after a bang he stays afraid a while (aftertaste)", st["mood"] == "afraid" and st["why"] == "3.3", st)
_, st = run("0.1:V35 2.5:Q 4:Q", 6.0)
ok &= check("blowing on the mic is no bang", st["base"] != "afraid", st)
_, st = run("0.2:a0,-1,0", 2.0)
ok &= check("held upside down -> puzzled", st["reaction"] == "upside" and st["mood"] == "puzzled", st)
_, st = run("0.2:a0,-1,0 2.0:a0,1,0", 2.6)
ok &= check("turned back over: puzzled no more", st["reaction"] != "upside" and st["mood"] != "puzzled", st)
_, st = run("0.3:a0,0,0 0.6:a0,1,0", 1.2)
ok &= check("dropped (free fall) -> shocked, then afraid", st["reaction"] == "dropped" and st["mood"] == "shocked" and st["base"] == "afraid", st)
_, st = run("0.2:a0,0,-1 1.6:a0,1,0 2.0:a0,0,-1 3.4:a0,1,0", 4.0)
ok &= check("put to bed and picked up twice in a row -> indignant", st["reaction"] == "woke" and st["mood"] == "indignant", st)
_, st = run("0.2:a0,0,-1 1.6:a0,1,0", 4.0)
ok &= check("just woken: sleepy for a while (situation)", st["mood"] == "sleepy" and st["why"] == "6.0", st)
_, st = run("0.1:H3 0.2:L2 0.4:N 0.5:N 0.6:N", 1.2)
ok &= check("three notifications at once -> dismayed", st["reaction"] == "flood" and st["mood"] == "dismayed" and st["why"] == "3.4", st)
_, st = run("0.1:H3 0.2:L2 0.4:N 6:N 12:N", 12.5)
ok &= check("notifications one by one: no flood", st["reaction"] != "flood" and st["base"] != "dismayed", st)
_, st = run("0.2:L2 0.4:C1 0.7:P", 1.2)
ok &= check("call answered -> he nods (yes)", st["reaction"] == "answered" and st["mood"] == "yes", st)
_, st = run("0.2:L2 0.4:C1 0.7:B", 1.2)
ok &= check("call declined -> he shakes his head (no)", st["reaction"] == "declined" and st["mood"] == "no", st)
_, st = run("0.2:L2 0.4:C1 0.8:C0", 1.4)
ok &= check("missed call -> puzzled", st["reaction"] == "missed" and st["mood"] == "puzzled", st)
_, st = run("0.2:L1 0.5:P", 1.0)
ok &= check("phone paired -> yes", st["reaction"] == "paired" and st["mood"] == "yes", st)
_, st = run("0.2:T6 0.6:d233,233 0.65:u", 1.2)
ok &= check("back after 6 h, loved enough -> glad (love, then happy for a while)",
            st["reaction"] == "glad" and st["mood"] == "love" and st["base"] == "happy", st)
_, st = run("0.2:T10 0.6:d233,233 0.65:u", 1.2)
ok &= check("back after 10 h, neglected -> sulks (hurt)", st["reaction"] == "sulks" and st["mood"] == "hurt" and st["why"] == "3.5", st)
stroke_late = " ".join(f"{1.05 + i * 0.05:.2f}:m{150 if i % 8 < 4 else 320},233" for i in range(70))
_, st = run("0.2:T10 0.6:d233,233 0.65:u 1.0:d150,233 " + stroke_late, 5.0)
ok &= check("sulking, stroked -> made up", st["why"] != "3.5", st)
for card in ("stoned", "pinkeye"):
    _, st = run(f"0.2:R{card}", 1.0)
    ok &= check(f"rare card -> {card}", st["mood"] == card and st["why"].startswith("1."), st)
_, st = run("0.1:J15", 1.0)
ok &= check("battery 15% -> nervous", st["mood"] == "nervous" and st["why"] == "2.3", st)
_, st = run("0.1:J3", 1.0)
ok &= check("battery 3% -> sick", st["mood"] == "sick" and st["why"] == "2.0", st)
_, st = run("0.1:J50 0.4:J50+ 0.6:T0.05", 6.0)
ok &= check("on the charger a while -> comfy", st["mood"] == "comfy" and st["why"] == "6.2", st)
_, st = run("0.2:W", 20.0)
ok &= check("out on a walk -> curious / amazed", st["mood"] in ("curious", "amazed") and st["why"] == "6.1", st)
_, st = run("0.3:F 0.6:F", 1.0)
ok &= check("fed twice when full -> disgusted", st["reaction"] == "enough" and st["mood"] == "disgusted", st)
_, st = run("0.2:T8 0.5:G", 1.0)
ok &= check("bored, offered a game -> yes", st["reaction"] == "play" and st["mood"] == "yes", st)
_, st = run("0.2:T8.5", 1.0)
ok &= check("20:30 -> the evening palettes", st["why"].startswith("7.") and int(st["why"][2:]) >= 4, st)
def xo(turns):  # endless noughts and crosses with Pip: each turn taps cells in this order, the first free one counts
    ev, t = ["0.1:oxo"], 0.6
    for pri in turns:
        for c in map(int, pri):
            ev += [f"{t:.2f}:d{137 + c % 3 * 96},{137 + c // 3 * 96}", f"{t + 0.02:.2f}:u"]
            t += 0.04
        t += 0.8
    return run(" ".join(ev), round(t, 2))[1]
games = {}
for turns in (["715428360", "527461308", "380176542", "082634751"],
              ["385761204", "508623174", "053426187", "843025716", "836427105", "128704356"]):
    st = xo(turns)
    games[st["reaction"]] = st
    ok &= check(f"noughts and crosses: {st['reaction']} -> " + ("smug" if st["reaction"] == "won" else "no, then indignant"),
                (st["reaction"], st["mood"], st["base"]) in (("won", "smug", "smug"), ("lost", "no", "indignant")), st)
ok &= check("noughts and crosses: he both won and lost (if not, Pip's moves changed: pick new taps)", set(games) == {"won", "lost"}, games)
# yes / no: the eyes swing up and down / side to side
for name, axis in (("yes", 1), ("no", 0)):
    pos = [eyes(run(f"0:n{name}", 1.5 + i * 0.06, "sw")[0])[:2] for i in range(8)]
    swing = [max(p[k] for p in pos) - min(p[k] for p in pos) for k in (0, 1)]
    ok &= check(f"{name}: the eyes swing {'up and down' if axis else 'side to side'}", swing[axis] > 12 and swing[axis] > 2 * swing[1 - axis], swing)

# apps: open the menu with the top button
face_swipe = "0.5:d360,240 0.6:m300,240 0.7:m200,240 0.75:u"
open_honeycomb = "0.01:H0 0.5:P"  # Тишина (hidden in the Style app) keeps the honeycomb tests
_, st = run(face_swipe, 1.2)
ok &= check("quick swipe on Pip stays on the face without petting", st["screen"] == "pip" and st["reaction"] != "pet", st)
_, st = run(open_honeycomb + " 1.2:d233,233 1.25:u", 1.8)
ok &= check("honeycomb: tap the middle icon -> clock", st["screen"] == "clock", st)
_, st = run(open_honeycomb + " 1.2:d171,125 1.25:u", 1.8)
ok &= check("honeycomb: tap a neighbour -> care", st["screen"] == "care", st)
_, st = run(open_honeycomb + " 1.2:d330,330 1.3:m260,260 1.4:m180,180 1.45:u 2.2:P", 2.8)
ok &= check("honeycomb: pan, top button opens the app now in focus (not clock)", st["screen"] not in ("clock", "menu", "pip"), st)
_, st = run(open_honeycomb + " 1.2:d40,233 1.25:u 1.35:d40,233 1.4:u", 1.9)
ok &= check("honeycomb: double tap on nothing -> Pip", st["screen"] == "pip", st)
_, st = run("0.01:H0 0.2:Y 0.5:P 1.2:d330,196 1.3:m250,196 1.4:m160,196 1.45:u 2:d233,196 2.05:u", 2.6)
ok &= check("carousel style still works: flick, tap -> care", st["screen"] == "care", st)
_, st = run(open_honeycomb + " 1.2:d233,233 1.25:u 2:d233,150 2.05:m233,220 2.1:m233,300 2.15:u", 2.8)
ok &= check("swipe down in an app keeps it open", st["screen"] == "clock", st)
_, st = run("0.2:P 0.7:P", 1.2)
ok &= check("top button: Pip -> menu -> the app in the middle", st["screen"] == "clock", st)
for theme in (1, 3):
    events = f"0.05:H{theme} 0.2:P"
    first, st = run(events, 0.2)
    settled, _ = run(events, 0.47)
    ok &= check(f"theme {theme}: the first menu refresh shows the full menu",
                st["screen"] == "menu" and first.tobytes() == settled.tobytes(), st)
    events = f"0.05:H{theme} 0.2:oqr 0.3:B"
    first, st = run(events, 0.3)
    settled, _ = run(events, 0.5)  # before the terminal's cursor starts blinking
    ok &= check(f"theme {theme}: returning during the app transition shows the full menu",
                st["screen"] == "menu" and first.tobytes() == settled.tobytes(), st)
_, st = run("0.2:oqr 0.6:B 1.2:B", 1.8)
ok &= check("bottom button: app -> menu -> Pip", st["screen"] == "pip", st)
for theme in (1, 3):
    _, st = run(f"0.05:H{theme} 0.3:B", 1.0)
    ok &= check(f"theme {theme}: bottom button on Pip opens the stats", st["screen"] == "care", st)
    _, st = run(f"0.05:H{theme} 0.3:B 0.65:B", 1.2)
    ok &= check(f"theme {theme}: bottom button returns from the stats to Pip", st["screen"] == "pip", st)
_, st = run("0.2:T13 0.8:B", 1.2)
ok &= check("bottom button opens stats while Pip dozes with the display on",
            st["screen"] == "care" and st["asleep"] == "1", st)
_, st = run("0.2:ostopwatch 0.5:P 1.0:P 1.4:B", 1.8)
ok &= check("stopwatch keeps both buttons (start/lap, reset)", st["screen"] == "stopwatch", st)
_, st = run("0.2:otimer 0.6:d179,325 0.65:u", 3.0)
ok &= check("timer starts", st["screen"] == "timer", st)
_, st = run("0.01:H0 0.2:otimer 0.4:d62,320 0.5:m85,350 0.6:m100,372 0.7:u 0.9:d179,325 0.95:u", 64)  # knob to 1 min, start
ok &= check("1-minute timer rings: back to Pip, surprised", st["screen"] == "pip" and st["reaction"] == "time's", st)
_, st = run("0.3:S 1.0:S 1.8:S 2.5:S 3.3:S 4.0:S", 4.5)
ok &= check("shaken three times in a row -> dull for a while", st["mood"] == "dull" and st["reaction"] == "shaken", st)

# Manual sleep starts from Pip's stats and only three quick taps can wake him.
manual = "0.05:H1 0.2:B 0.6:d350,365 0.68:u"
triple = " 1:d233,235 1.08:u 1.2:d233,235 1.28:u 1.4:d233,235 1.48:u"
for inputs in ("", " 1:P 1.2:P 1.4:B 1.6:a0,0,-1 2.4:a0,1,0",
               triple.rsplit(" 1.4:", 1)[0], triple.replace("1.4:", "2.4:").replace("1.48:", "2.48:"),
               triple.replace("1.48:u", "1.45:m300,235 1.55:u"), triple.replace("1.48:u", "1.8:u")):
    _, st = run(manual + inputs, 3.0)
    ok &= check(f"manual sleep holds ({inputs.strip() or 'stats button'})",
                st["screen"] == "pip" and st["display"] == "0" and st["asleep"] == "1", st)
img, st = run(manual + triple, 2.8)
ok &= check("three taps start the wake animation on Pip's face",
            st["screen"] == "pip" and st["display"] == "1" and st["asleep"] == "0" and eyes(img)[2] > 0, st)
_, st = run(manual + " 61:! 61:d233,235 61.08:u 61.2:d233,235 61.28:u 61.4:d233,235 61.48:u", 62.5)
ok &= check("the first tap counts after a touch timeout in long manual sleep",
            st["display"] == "1" and st["asleep"] == "0", st)
_, st = run(manual + triple.replace("1.48:u", "1.45:! 1.48:u"), 2.8)
ok &= check("releasing an interrupted touch does not wake Pip", st["display"] == "0", st)
_, st = run(manual + triple + " 1.65:B", 2.2)
ok &= check("bottom button opens stats as soon as the wake animation starts", st["screen"] == "care", st)
_, st = run(manual + triple, 5.5)
ok &= check("wake animation finishes without forwarding the tap", st["reaction"] == "awake", st)

_, st = run("0.05:H3 0.2:B 0.6:d343,315 0.68:u", 1.2)
ok &= check("manual sleep is also in the diagnostic stats", st["screen"] == "pip" and st["display"] == "0", st)

locked = "0.05:w1 0.2:a0,0,-1 3:a0,1,0 3.15:P 3.25:N1"
_, st = run(locked + " 3.4:d233,235 3.48:u", 4)
ok &= check("triple-tap setting blocks flip, button, phone and one tap after face-down sleep",
            st["display"] == "0", st)
_, st = run(locked + " 3.4:d233,235 3.48:u 3.6:d233,235 3.68:u 3.8:d233,235 3.88:u", 5)
ok &= check("triple-tap setting wakes after face-down sleep", st["display"] == "1" and st["asleep"] == "0", st)
_, st = run("0.05:w1 31:a0,1,0 32:P 32.2:d233,235 32.28:u", 33)
ok &= check("triple-tap setting blocks pickup and one tap after idle sleep", st["display"] == "0", st)

locked_phone = "0:E1 0:z3 0:w1 0:L2 "
for mode, audible in [(locked_phone, False), (locked_phone + "0:l1", True),
                      (locked_phone + "0:l1 0:v0", False), (locked_phone + "0:l1 0:l0", False),
                      ("0:l1 0:L2 " + manual, False)]:
    wav = os.path.join(tmp, "locked.wav")
    _, st = run(mode + " 5:N1", 6, wav=wav)
    with wave.open(wav, "rb") as audio:
        audio.setpos(audio.getframerate() * 5)
        sound = any(audio.readframes(audio.getframerate()))
    ok &= check("locked notification sound " + mode,
                sound == audible and st["display"] == "0" and st["screen"] == "pip", st)
_, st = run(locked_phone + "5:N1 5.2:d233,235 5.28:u 5.4:d233,235 5.48:u 5.6:d233,235 5.68:u"
            " 6.2:onotify 6.8:P 7.3:P", 8)
ok &= check("silent notification can be read after unlocking", st["phone"] == "note_dismiss", st)

# themes: picked in the Style app, the list menu, and every app opening in every theme
_, st = run("0.05:H3 0.2:ostyle 0.5:d233,194 0.55:u 0.9:P", 1.4)
ok &= check("Style app (Диагностика): tap Приборка, top button applies -> theme 1", st["theme"] == "1" and st["screen"] == "menu", st)
_, st = run("0.05:H1 0.2:ostyle 0.6:d233,200 0.65:u", 1.4)
ok &= check("Style app (Приборка): tap Диагностика -> theme 3; Тишина and Apple are not offered", st["theme"] == "3" and st["screen"] == "menu", st)
_, st = run("0.2:ostyle 0.6:d233,200 0.65:u 1.2:ostyle 1.5:d233,194 1.55:u 1.9:P 2.5:P", 3.0)
ok &= check("style back and forth from inside the Style app, then the menu opens the app in focus again", st["theme"] == "1" and st["screen"] == "style", st)
_, st = run("0.3:P", 0.8)
ok &= check("Приборка is the default style", st["theme"] == "1", st)
_, st = run("0.1:H1 0.5:P 1.2:d233,233 1.25:u", 1.8)
ok &= check("Приборка list menu: tap the middle row -> clock", st["screen"] == "clock", st)
_, st = run("0.1:H1 0.5:P 1.2:d233,300 1.25:m233,260 1.3:m233,244 1.6:u 2.2:d233,233 2.25:u", 2.8)
ok &= check("list menu: drag up a row, hold, let go, tap the middle -> care", st["screen"] == "care", st)
_, st = run("0.1:H3 0.2:P 0.5:d233,330 0.53:m233,280 0.56:m233,230 0.59:m233,180 0.6:u 2.2:P 2.7:P", 3.2)
ok &= check("list menu: a flick coasts to Games, then opens the first game", st["screen"] == "ball", st)
app_ids = ["bt", "clock", "care", "qr", "badge", "games", "xo", "eight", "coin", "dice", "maze", "fruit", "wheel", "timer", "stopwatch", "ball", "style", "notify", "music", "camera", "recorder"]
# the maze: the physics on its own (perfect mazes, a steered ball gets out, nothing shakes it through a wall), then the app
r = subprocess.run([os.path.join(os.path.dirname(sim), "maze_test")], capture_output=True, text=True)
ok &= check("maze: perfect mazes, a steered ball gets out, never through a wall (maze_test)", r.returncode == 0, r.stderr.strip())
def blob(img):  # the ball: the only white thick enough for a 9x9 square (walls are 4-5 px)
    w = lambda x, y: img.getpixel((x, y)) > 200
    pts = [(x, y) for y in range(70, 400, 2) for x in range(70, 400, 2) if all(w(x + dx, y + dy) for dx in (-4, 0, 4) for dy in (-4, 0, 4))]
    return (sum(p[0] for p in pts) / len(pts), sum(p[1] for p in pts) / len(pts)) if pts else None
held = "0:a0,0.6,0.8 0.1:H1 0.3:omaze"
b0, b1 = blob(run(held, 0.9)[0]), blob(run(held + " 1.0:a0,0.9,0.43 2.0:a-0.4,0.82,0.4", 3.4)[0])
ok &= check("maze: tilt down, then right -> the ball rolls down and right", b0 and b1 and b1[1] > b0[1] + 30 and b1[0] > b0[0] + 30, (b0, b1))
_, st = run(held + " 1.0:P", 1.4)
ok &= check("maze: top button deals a new one, stays in the app", st["screen"] == "maze", st)
_, st = run("0.1:H1 0.3:ogames 0.8:B", 1.6)
ok &= check("games in the list menu: bottom button goes back to the menu, not to Pip", st["screen"] == "menu", st)
_, st = run("0.1:H1 0.3:odice 0.6:B", 1.4)
ok &= check("back out of a game lands in the list menu (on the games)", st["screen"] == "menu", st)
_, st = run("0.1:L2 0.4:N", 0.9)
ok &= check("a notification shows a banner (its text hidden by default)", st["screen"] == "banner", st)
_, st = run("0.1:L2 0.3:onotify 0.6:d233,86 0.65:u 0.9:B 1.3:N", 1.7)
ok &= check("privacy off: no banner, nothing kept", st["screen"] != "banner", st)
_, st = run("0.05:H1", 33)
ok &= check("left alone 30 s: the screen sleeps", st["display"] == "0", st)
_, st = run("0.05:H1 34:d233,233 34.1:u", 36)
ok &= check("asleep: a touch wakes him", st["display"] == "1", st)
_, st = run("0.05:H1 0:a0,0,1 34:a0,0.6,0.8", 36)
ok &= check("asleep: picked up (turned) wakes him", st["display"] == "1", st)
_, st = run("0.05:H1 0.3:obadge", 36)
ok &= check("the badge holds him awake", (st["display"], st["screen"]) == ("1", "badge"), st)
img, st = run("0.3:Z", 40); img = img.convert("RGB")
ok &= check("updating: the notice stays lit until the reset", st["display"] == "1" and img.getpixel((233, 140)) == (0, 0, 0) and max(img.crop((120, 170, 346, 210)).getdata()) > (200, 200, 200), st)
for t in range(4):
    bad = []
    for a in app_ids:
        img, st = run(f"0.1:H{t} 0.3:o{a}", 0.9, "th")
        lit = sum(1 for y in range(0, 466, 6) for x in range(0, 466, 6) if abs(img.getpixel((x, y)) - img.getpixel((233, 8))) > 40)
        want = "menu" if a == "games" and t in (1, 3) else a  # in the list menu, "games" turns the list into the games
        if st["screen"] != want or lit < 20: bad.append((a, st["screen"], lit))
    ok &= check(f"theme {t}: all {len(app_ids)} apps open and draw something", not bad, bad)

# Диагностика: the terminal layouts drive the same apps through the buttons the hints promise
_, st = run("0.1:H3 0.2:P 0.5:d233,300 0.55:m233,260 0.6:m233,244 0.9:u 1.5:P", 1.9)
ok &= check("Диагностика list: drag up a row, top button opens the focused app -> care", st["screen"] == "care", st)
_, st = run("0.1:H3 0.2:ostopwatch 0.5:B", 0.9)
ok &= check("stopwatch at zero: bottom button leaves -> menu", st["screen"] == "menu", st)
_, st = run("0.1:H3 0.2:otimer 0.4:d243,40 0.45:m240,40 0.5:u 0.8:P", 63.5)
ok &= check("Диагностика timer: ring set to 1 min, top button starts, it rings", st["screen"] == "pip" and st["reaction"] == "time's", st)

# the iPhone (a fake one): pairing, the banner, calls, music and the camera send the right commands back
_, st = run("0.1:H3 0.2:L1", 0.6)
ok &= check("phone: pairing shows the code on top", st["screen"] == "pair", st)
_, st = run("0.1:H3 0.2:L1 0.5:P", 0.9)
ok &= check("phone: top button confirms the code -> pair_ok, back to Pip", st["phone"] == "pair_ok" and st["screen"] == "pip", st)
_, st = run("0.1:H3 0.2:L2 0.4:N", 0.8)
ok &= check("phone: a notification drops a banner over Pip", st["screen"] == "banner", st)
_, st = run("0.1:H3 0.2:L2 0.4:N", 7.0)
ok &= check("phone: the banner goes by itself after 6 s", st["screen"] == "pip", st)
_, st = run("0.1:H3 0.2:L2 0.4:N 0.8:P 1.3:P", 1.7)
ok &= check("phone: banner -> top opens it -> top again marks it read on the phone", st["phone"] == "note_dismiss" and st["screen"] == "notify", st)
_, st = run("0.1:H3 0.2:L2 0.4:N 0.5:N 0.6:N 0.8:onotify 1.2:B", 1.6)
ok &= check("phone: the notification list leaves with the bottom button", st["screen"] == "menu", st)
_, st = run("0.1:H3 0.2:L2 0.4:C1", 0.8)
ok &= check("phone: an incoming call takes the screen", st["screen"] == "call", st)
_, st = run("0.1:H3 0.2:L2 0.4:C1 0.7:B", 1.0)
ok &= check("phone: bottom button declines the call", st["phone"] == "call_decline" and st["screen"] == "pip", st)
_, st = run("0.1:H3 0.2:L2 0.3:M1 0.4:omusic 0.8:P", 1.1)
ok &= check("phone: music, top button -> play_pause", st["phone"] == "play_pause" and st["screen"] == "music", st)
_, st = run("0.1:H3 0.2:L2 0.3:M1 0.4:omusic 0.8:d330,240 0.83:m230,240 0.86:m120,240 0.9:u", 1.2)
ok &= check("phone: music, swipe left -> next track", st["phone"] == "next", st)
_, st = run("0.1:H3 0.2:L2 0.3:M1 0.4:omusic 0.8:d233,200 0.9:m233,240 1.0:m233,280 1.1:m233,320 1.2:u", 1.5)
ok &= check("phone: music, drag down turns the volume down and stays in the app", st["phone"] == "vol_down" and st["screen"] == "music", st)
_, st = run("0.1:H3 0.2:L2 0.4:ocamera 0.8:P", 4.2)
ok &= check("phone: camera, top button, 3 s countdown -> one shot", st["shots"] == "1" and st["screen"] == "camera", st)
_, st = run("0.1:H3 0.2:L2 0.4:ocamera 0.8:P 1.5:B", 4.2)
ok &= check("phone: camera, bottom button cancels the countdown", st["shots"] == "0", st)
# The retired apps cannot be opened, including through the debug command.
for app in ("noise", "torch", "remote"):
    _, st = run(f"0.1:H1 0.3:o{app}", 0.8)
    ok &= check(f"menu: {app} is gone", st["screen"] == "pip", st)
_, st = run("0.1:H3 0.2:X1", 0.6)
ok &= check("computer: pairing asks for confirmation", st["screen"] == "pair" and st["host"] == "pairing", st)
_, st = run("0.1:H3 0.2:X1 0.5:P", 0.9)
ok &= check("computer: top button confirms pairing", st["host"] == "on" and st["screen"] == "pip", st)

# Both input paths animate each game. Returning to the games during a spin cancels the timer.
for app in ("fruit", "wheel"):
    opened = f"0.1:H1 0.3:o{app}"
    idle, _ = run(opened, 0.9)
    for name, action in (("tap", "0.5:d233,233 0.6:u"), ("shake", "0.5:S 0.8:S")):
        moving, st = run(opened + " " + action, 0.95)
        settled, end = run(opened + " " + action, 4)
        arena = (95, 116, 372, 350)
        ok &= check(f"{app}: {name} starts and settles a spin", st["screen"] == end["screen"] == app and
                    moving.crop(arena).tobytes() != idle.crop(arena).tobytes() and
                    moving.tobytes() != settled.tobytes(), (st, end))
        if app == "wheel":
            winner = settled.getpixel((233, 151))
            hub = settled.getpixel((233, 250))
            ok &= check(f"wheel: {name} stops on the color shown in the hub", abs(winner - hub) < 8, (winner, hub))
    _, st = run(opened + " 0.5:d233,233 0.6:u 0.9:B", 3)
    ok &= check(f"{app}: back during a spin returns to the games", st["screen"] == "menu", st)
# With the simulator’s fixed seed at 20 fps, the seventh spin lands three lemons.
jackpot = "0.1:H1 0.3:ofruit" + "".join(f" {t:.2f}:d233,233 {t + .1:.2f}:u" for t in (0.5 + 3.5 * i for i in range(7)))
celebration, _ = run(jackpot, 24.05, fps=20)
finished, _ = run(jackpot, 25.2, fps=20)
symbols = [finished.crop((x - 30, 199, x + 30, 259)).tobytes() for x in (138, 232, 326)]
confetti = (65, 122, 401, 170)
ok &= check("fruit: three matching symbols trigger temporary confetti",
            len(set(symbols)) == 1 and celebration.crop(confetti).tobytes() != finished.crop(confetti).tobytes(), "")

# the music app on a computer: the same gestures as media keys; with the phone here too a tap picks which one
_, st = run("0.1:H1 0.1:X2 0.3:omusic 0.6:P", 1.0)
ok &= check("music on a computer: top button -> play/pause media key", st["media"] == "play_pause" and st["screen"] == "music", st)
_, st = run("0.1:H1 0.1:X2 0.3:omusic 0.6:d330,240 0.63:m230,240 0.66:m120,240 0.7:u", 1.2)
ok &= check("music on a computer: swipe left -> next track key", st["media"] == "track_next", st)
_, st = run("0.1:H1 0.1:X2 0.3:omusic 0.6:d233,200 0.7:m233,240 0.8:m233,280 0.9:m233,320 1.0:u", 1.5)
ok &= check("music on a computer: drag down -> volume down key, stays in the app", st["media"] == "vol_down" and st["screen"] == "music", st)
_, st = run("0.1:H1 0.1:X2 0.15:L2 0.2:M1 0.3:omusic 0.6:P", 1.0)
ok &= check("music with the phone and a computer: the computer by default", st["media"] == "play_pause" and st["phone"] == "-", st)
_, st = run("0.1:H1 0.1:X2 0.15:L2 0.2:M1 0.3:omusic 0.6:d233,233 0.65:u 1.0:P", 1.4)
ok &= check("music with both: a tap -> the iPhone gets the next press", st["phone"] == "play_pause" and st["media"] == "-", st)
_, st = run("0.1:H1 0.1:X2 0.15:L2 0.2:M1 0.3:omusic 0.6:d233,233 0.65:u 1.0:d233,233 1.05:u 1.5:P", 1.9)
ok &= check("music with both: a second tap -> back to the computer", st["media"] == "play_pause" and st["phone"] == "-", st)
_, st = run("0.1:H1 0.1:X2 0.15:L2 0.2:M1 0.3:omusic 0.6:X0 0.9:P", 1.3)
ok &= check("music: the computer leaves -> the iPhone's music again", st["phone"] == "play_pause" and st["screen"] == "music", st)
for t in range(4):
    img, st = run(f"0.1:H{t} 0.1:X2 0.3:omusic", 0.8, "th")
    lit = sum(1 for y in range(0, 466, 6) for x in range(0, 466, 6) if abs(img.getpixel((x, y)) - img.getpixel((233, 8))) > 40)
    ok &= check(f"theme {t}: music on a computer draws", st["screen"] == "music" and lit > 20, (st["screen"], lit))
for t in (0, 2):
    bad = []
    for a in ("notify", "music", "camera"):
        img, st = run(f"0.1:H{t} 0.15:L2 0.25:M1 0.3:o{a} 0.5:N", 0.9, "th")  # in the list app a new one lands in the list
        lit = sum(1 for y in range(0, 466, 6) for x in range(0, 466, 6) if abs(img.getpixel((x, y)) - img.getpixel((233, 8))) > 40)
        if st["screen"] != (a if a == "notify" else "banner") or lit < 20: bad.append((a, st["screen"], lit))
    ok &= check(f"theme {t}: the phone apps draw with a phone connected (banners over the others)", not bad, bad)

# voice: the synth itself, and Pip speaking through the real paths
r = subprocess.run([os.path.join(os.path.dirname(sim), "voice_test")], capture_output=True, text=True)
ok &= check("voice: 16 sounds audible, ending, pitched right (voice_test)", r.returncode == 0, r.stderr.strip())
import wave, struct
def loudness(events, secs, windows):
    path = os.path.join(tmp, "v.wav")
    subprocess.run([sim, "--out", os.path.join(tmp, "v.png"), "--wav", path, "--secs", str(secs), "--events", events], check=True, capture_output=True)
    w = wave.open(path); d = struct.unpack(f"<{w.getnframes()}h", w.readframes(w.getnframes()))
    return [(sum(x * x for x in d[int(a * 16000):int(b * 16000)]) / max(1, int((b - a) * 16000))) ** .5 for a, b in windows]
quiet, poked = loudness("0.5:d233,233 0.55:u", 1.0, [(0, .45), (.5, .8)])
ok &= check("silent at rest, a poke says eep", quiet < 50 and poked > 1000, (quiet, poked))
rings = loudness("0.01:H0 0.2:otimer 0.4:d62,320 0.5:m85,350 0.6:m100,372 0.7:u 0.9:d179,325 0.95:u", 63, [(61.0, 62.5)])[0]
ok &= check("the timer sings when it rings", rings > 1000, rings)
ticks = loudness("0.1:H3 0.2:P 0.6:d233,330 0.63:m233,280 0.66:m233,230 0.69:m233,180 0.7:u", 2.0, [(0.3, 0.55), (0.6, 1.4)])
ok &= check("the menu wheel clicks as rows pass, silent before", ticks[0] < 50 and ticks[1] > 300, ticks)
curse = loudness("0:nswearing", 11, [(0, 0.5), (1.2, 4.8), (5.0, 5.5), (6.2, 9.8), (10.0, 10.5)])
ok &= check("swearing: one curse and its beep every 5 s, quiet between", min(curse[0::2]) > 1000 and max(curse[1::2]) < 50, curse)
mute = "0.05:v0 "
_, clicks = loudness(mute + "0.1:H3 0.2:P 0.6:d233,330 0.63:m233,280 0.66:m233,230 0.69:m233,180 0.7:u", 2.0, [(0.3, 0.55), (0.6, 1.4)])
silent_ring = loudness(mute + "0.01:H0 0.2:otimer 0.4:d62,320 0.5:m85,350 0.6:m100,372 0.7:u 0.9:d179,325 0.95:u", 63, [(61, 62.5)])[0]
before, after, resumed, new_poke = loudness("0.1:nswearing 0.3:v0 0.4:v1 2.0:d233,233 2.05:u", 2.5,
                                           [(0.15, 0.28), (0.32, 0.4), (0.42, 0.85), (2, 2.25)])
ok &= check("mute stops menu clicks and the timer", clicks == silent_ring == 0, (clicks, silent_ring))
ok &= check("mute cancels a phrase and re-enabling plays only new sounds",
            before > 1000 and after == resumed == 0 and new_poke > 1000, (before, after, resumed, new_poke))

# Quick QR: every code on screen must scan back to its link (a phone camera's job, done by OpenCV)
try:
    import cv2
    links = re.findall(r'"(https?://[^"]+)"', open(os.path.join(os.path.dirname(__file__), "..", "ui", "profile.c")).read())  # the default links
    for theme in (0, 3):  # dark modules on white, and the terminal's background-coloured modules on its ink plate
        ev = f"0.1:H{theme} 0.2:oqr"
        for k in range(len(links)):
            path = os.path.join(tmp, f"qr{k}.png")
            subprocess.run([sim, "--out", path, "--secs", str(0.6 + k * 0.6), "--events", ev], check=True, capture_output=True)
            got = cv2.QRCodeDetector().detectAndDecode(cv2.imread(path))[0]
            ok &= check(f"theme {theme}: QR {k + 1} scans to {links[k]}", got == links[k], got)
            t = 0.6 + k * 0.6  # swipe left to the next code
            ev += f" {t:.2f}:d330,240 {t + .03:.2f}:m230,240 {t + .06:.2f}:m120,240 {t + .09:.2f}:u"
except ImportError:
    print("skip  QR scan check (no OpenCV)")

_, st = run("0.1:H3 0.2:oqr 0.6:Ihttps://example.com 0.9:d330,240 0.93:m230,240 0.96:m120,240 1.0:u 1.1:I", 1.7)
ok &= check("Quick QR refreshes safely as saved links are added and removed", st["screen"] == "qr", st)

names = subprocess.run([sim, "--list"], check=True, capture_output=True, text=True).stdout.split()
ok &= check(f"{len(names)} moods, all with a table entry", len(names) >= 40, names)
for n in names:  # every mood shows up as itself and draws eyes (asleep is a thin line, still bright)
    img, st = run(f"0:n{n}", 2.0, "m")
    ok &= check(f"mood {n} renders", st["mood"] == n and eyes(img)[2] > 0, st)
print("ok" if ok else "FAILED")
sys.exit(0 if ok else 1)
