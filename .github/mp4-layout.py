"""How far apart picture and sound of the same moment are stored in an MP4, and odd times in it."""
import json, subprocess, sys
raw = subprocess.run(["ffprobe", "-v", "error", "-show_entries", "packet=codec_type,pts_time,dts_time,pos",
                      "-of", "json", sys.argv[1]], capture_output=True, text=True, check=True).stdout
packets = [p for p in json.loads(raw)["packets"] if "pos" in p and "pts_time" in p]
track = {k: [p for p in packets if p["codec_type"] == k] for k in ("video", "audio")}
for kind, list_ in track.items():
    pts = sorted(float(p["pts_time"]) for p in list_)
    dts = [float(p.get("dts_time", p["pts_time"])) for p in list_]
    print(kind, len(list_), "samples, pts", pts[0], "..", pts[-1], "largest gap", round(max(b - a for a, b in zip(pts, pts[1:])), 3),
          "dts backwards", sum(b < a for a, b in zip(dts, dts[1:])),
          "pts-dts", round(min(float(p["pts_time"]) - d for p, d in zip(list_, dts)), 3), "..",
          round(max(float(p["pts_time"]) - d for p, d in zip(list_, dts)), 3))
worst = (0, 0)
audio = {round(float(p["pts_time"])): int(p["pos"]) for p in track["audio"]}
for p in track["video"]:
    second = round(float(p["pts_time"]))
    if second in audio:
        worst = max(worst, (abs(audio[second] - int(p["pos"])), second))
print("largest distance", worst[0], "bytes at second", worst[1])
