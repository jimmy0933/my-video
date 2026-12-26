#!/usr/bin/env python3
"""The shrunken release APK, used from outside like a person does: R8 leaves out what it takes for
unused, and the other tests only see the debug APK. Needs adb and ffprobe."""
import http.server, json, os, re, subprocess, sys, threading, time, urllib.parse
import xml.etree.ElementTree as ET

APP, PORT, OUT, FOLDER = "com.jimmy.myvideo", 8123, "device-out", "/sdcard/Movies/MyVideo"
SITE = "app/src/androidTest/assets/site"
PAGE = """<!doctype html><meta charset=utf-8><meta name=viewport content="width=device-width"><title>%s</title>
<body style="margin:0"><video id=v controls style="display:block;width:300px;height:170px"></video><script src=/hls.min.js></script>
<script>var s=%s;if(/m3u8/.test(s)){var h=new Hls();h.loadSource(s);h.attachMedia(v)}else v.src=s</script>"""


def title(source): return "Release " + source.strip("/").replace("/", " ")


class Site(http.server.SimpleHTTPRequestHandler):
    def __init__(self, *a): super().__init__(*a, directory=SITE)
    def log_message(self, *a): pass
    def do_GET(self):
        if not self.path.startswith("/page/"): return super().do_GET()
        source = urllib.parse.unquote(self.path[5:])
        data = (PAGE % (title(source), json.dumps(source))).encode()
        self.send_response(200)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)


def adb(*args, raw=False):
    out = subprocess.run(["adb", *args], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=90).stdout
    return out if raw else out.decode("utf-8", "replace")


def nodes():
    text = adb("exec-out", "uiautomator", "dump", "/dev/tty")
    start, end = text.find("<?xml"), text.rfind("</hierarchy>")
    if start < 0 or end < 0: return []  # the screen never stood still; asked again
    return list(ET.fromstring(text[start:end + 12].encode()).iter("node"))


def label(node): return node.get("text") or node.get("content-desc") or ""


def wait(what, get, seconds=60):
    end = time.time() + seconds
    while time.time() < end:
        found = get()
        if isinstance(found, ET.Element) or found: return found  # an element without children counts as false
        time.sleep(0.7)
    raise AssertionError("not seen: " + what + "; on the screen: " + " | ".join(filter(None, map(label, nodes()))))


def seen(pattern, seconds=60):
    return wait(pattern, lambda: next((n for n in nodes() if re.search(pattern, label(n))), None), seconds)


def touch(node):
    x1, y1, x2, y2 = map(int, re.findall(r"\d+", node.get("bounds")))
    adb("shell", "input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))


def tap(pattern, seconds=60): touch(seen(pattern, seconds))


def files(): return {n.strip() for n in adb("shell", "ls", FOLDER).splitlines() if n.strip().endswith(".mp4")}


def check(name):
    """Picture and sound as every player takes them, and the whole length."""
    path = os.path.join(OUT, "release.mp4")
    adb("pull", FOLDER + "/" + name, path)
    info = json.loads(subprocess.check_output(["ffprobe", "-v", "error", "-show_streams", "-show_format", "-of", "json", path]))
    codecs = sorted(s["codec_name"] for s in info["streams"])
    assert codecs == ["aac", "h264"], codecs
    assert float(info["format"]["duration"]) > 5, info["format"]["duration"]


def download(source):
    before = files()
    adb("shell", "am", "start", "-n", APP + "/.MainActivity", "-a", "android.intent.action.SEND", "-t", "text/plain",
        "--es", "android.intent.extra.TEXT", "http://127.0.0.1:%d/page%s" % (PORT, source))
    seen("^" + re.escape(title(source)) + "$")  # not the page before it, which has the same button
    tap("^下載這部影片$")
    tap(r"^(\d+P|原始畫質|原始檔案)$")
    check(wait("the saved file", lambda: files() - before, 120).pop())


def picture():
    """The middle of the screen."""
    raw = adb("exec-out", "screencap", raw=True)
    width, height = int.from_bytes(raw[:4], "little"), int.from_bytes(raw[4:8], "little")
    head = len(raw) - width * height * 4
    return b"".join(raw[head + (y * width + width // 4) * 4: head + (y * width + width * 3 // 4) * 4]
                    for y in range(height * 45 // 100, height * 55 // 100, 4))


def play():
    tap("^下載管理$")
    seen("^下載紀錄$")
    # The browser stays under the list, and its page has a title like the entries.
    touch(wait("an entry", lambda: next((n for n in nodes() if label(n).startswith("Release ")
                                         and n.get("class") != "android.webkit.WebView"), None)))
    time.sleep(2)
    one = picture()
    time.sleep(1.5)
    two = picture()
    assert len(set(one)) > 20, "nothing but black"
    assert sum(a != b for a, b in zip(one, two)) > len(one) // 200, "the picture stands still"
    assert not any(label(n) == "下載紀錄" for n in nodes()), "the player did not open"


def convert():
    """The other half of Media3: decode, draw with OpenGL, encode."""
    before = files()
    size = re.findall(r"\d+", adb("shell", "wm", "size"))
    for left in range(4, -1, -1):
        # The controls hide themselves; a tap in the upper part only brings them back.
        if not any(label(n) == "更多" for n in nodes()):
            adb("shell", "input", "tap", str(int(size[0]) // 2), str(int(size[1]) // 5))
        try:
            tap("^更多$", 4)
            tap("^轉成相容的 MP4", 5)
            break
        except AssertionError:
            if not left: raise
    seen("已轉成 H.264 MP4", 180)
    check((files() - before).pop())


def settings():
    adb("shell", "input", "keyevent", "BACK")
    tap("^更多$")
    tap("^設定$")
    seen("^阻擋廣告$")


def main():
    threading.Thread(target=http.server.ThreadingHTTPServer(("127.0.0.1", PORT), Site).serve_forever, daemon=True).start()
    adb("uninstall", APP)
    print(adb("install", "app/build/outputs/apk/release/app-release.apk"))
    adb("shell", "pm", "grant", APP, "android.permission.POST_NOTIFICATIONS")
    adb("reverse", "tcp:%d" % PORT, "tcp:%d" % PORT)
    adb("logcat", "-c")
    failed = 0
    steps = [("file", lambda: download("/movie_180p.mp4")), ("hls", lambda: download("/ts/master.m3u8")),
             ("mp3SoundToAac", lambda: download("/mp3/m.m3u8")), ("play", play), ("convert", convert), ("settings", settings)]
    for name, step in steps:
        try:
            step()
            print("PASSED release", name)
        except Exception as e:
            failed = 1
            print("FAILED release", name, type(e).__name__, e)
            with open(os.path.join(OUT, "release-" + name + ".xml"), "w") as f: f.write(adb("exec-out", "uiautomator", "dump", "/dev/tty"))
        with open(os.path.join(OUT, "release-" + name + ".png"), "wb") as f: f.write(adb("exec-out", "screencap", "-p", raw=True))
    log = adb("logcat", "-d")
    with open(os.path.join(OUT, "release-logcat.txt"), "w") as f: f.write(log)
    crash = re.search(r"FATAL EXCEPTION.*\n.*Process: " + re.escape(APP) + r"(.*\n){12}", log)
    if crash: print("FAILED release crash\n" + crash.group(0))
    return 1 if failed or crash else 0


sys.stdout.reconfigure(line_buffering=True)
sys.exit(main())
