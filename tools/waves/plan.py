"""Emit proof.tsv for the progressive Minecraft 26.3 capture harness."""
import os


def event(tick, action, value=""):
    print(tick, action, value, sep="\t")


def cmd(tick, command):
    event(tick, "command", command)


def change(tick, label, command, witness):
    event(tick, "mark", label)
    cmd(tick, command)
    event(tick + 1, "await-block", witness)
    event(tick + 2, "mark", label + "-confirmed")


def seed(room):
    cmd(1, "gamemode spectator")
    cmd(1, "difficulty peaceful")
    cmd(1, "gamerule minecraft:advance_time false")
    cmd(1, "gamerule minecraft:advance_weather false")
    cmd(1, "gamerule minecraft:random_tick_speed 0")
    cmd(1, "weather clear 1000000")
    cmd(1, "time set 4800")
    cmd(2, "tp @s 8.5 162.5 8.5 135 28")
    cmd(40, "fill -8 157 -8 23 178 23 air")
    cmd(42, "fill -4 160 -4 19 160 19 grass_block")
    cmd(43, "fill -4 160 8 19 160 19 white_concrete")
    if room:
        # Enclose the grid without covering a sampled floor face with a wall.
        cmd(44, "fill -1 161 -1 -1 166 16 stone")
        cmd(44, "fill 16 161 -1 16 166 16 stone")
        cmd(44, "fill 0 161 -1 15 166 -1 stone")
        cmd(44, "fill 0 161 16 15 166 16 stone")
        cmd(45, "fill -1 167 -1 16 167 16 stone")
        cmd(46, "setblock 6 161 6 short_grass")
        event(47, "await-block", "6 161 6 short_grass")
    else:
        cmd(45, "fill -4 167 -4 7 167 19 stone")
    event(48, "await-block", "7 167 7 stone")
    event(50, "await-block", "15 160 15 white_concrete")
    cmd(85, "save-all flush")
    event(110, "shot", "seed")
    event(125, "stop")


def measure(room):
    # The save already contains these blocks and the pose. The first prepare
    # after a cold launch is the join; rebuilding it here would time a bulk edit.
    event(2, "await-block", "15 160 15 white_concrete")
    event(300, "await-gi")
    event(310, "shot", "join-steady")
    if room:
        change(340, "lamp_place", "setblock 7 161 8 torch", "7 161 8 torch")
        event(790, "await-gi")
        event(800, "shot", "lamp-steady")
        change(830, "lamp_remove", "setblock 7 161 8 air", "7 161 8 air")
        event(835, "shot", "lamp-removed-early")
        event(1150, "await-gi")
        event(1160, "shot", "lamp-removed")
        change(1190, "aperture_open", "fill 6 167 6 8 167 8 air", "7 167 7 air")
        event(1540, "await-gi")
        event(1550, "shot", "aperture-open")
        change(1580, "aperture_close", "fill 6 167 6 8 167 8 stone", "7 167 7 stone")
        event(1585, "shot", "aperture-closed-early")
        event(1940, "await-gi")
        event(1950, "shot", "aperture-closed")
        event(1960, "mark", "end")
        event(1965, "stop")
    else:
        event(340, "mark", "sun_step")
        # One 120-tick quantizer bin, beyond its 90-tick hold boundary.
        cmd(340, "time set 4920")
        event(690, "await-gi")
        event(700, "shot", "sun-step-steady")
        event(730, "mark", "recenter")
        # x=22 crosses the +X hysteresis edge of a domain starting at -4.
        # The overlap is measured in world coordinates. Outgoing cells are tagged.
        cmd(730, "tp @s 22.5 162.5 8.5 90 28")
        event(1040, "await-gi")
        event(1050, "shot", "recenter-steady")
        event(1070, "mark", "end")
        event(1075, "stop")


mode = os.environ["LANTERN_WAVE_PLAN"]
if mode in ("seed-field", "seed-room"):
    seed(mode == "seed-room")
elif mode in ("field", "room"):
    measure(mode == "room")
elif mode == "daylight":
    event(300, "await-gi")
    event(315, "mark", "daylight")
    cmd(315, "gamerule minecraft:advance_time true")
    # At most 20 vanilla ticks/s. Use monotonic timestamps to select 60 real
    # seconds, independent of lag or of when the next render actually occurs.
    event(1560, "mark", "end")
    event(1561, "shot", "daylight-end")
    event(1575, "stop")
else:
    raise SystemExit(f"Unknown LANTERN_WAVE_PLAN {mode!r}")
