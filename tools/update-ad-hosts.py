#!/usr/bin/env python3
"""Builds app/src/main/assets/adhosts.bin from https://github.com/StevenBlack/hosts (MIT).

Usage: python3 tools/update-ad-hosts.py [hosts-file]   (downloads the list when no file is given)
The result is a sorted array of big-endian 64-bit FNV-1a hashes, read by AdFilter.kt.
"""
import pathlib, struct, sys, urllib.request

SOURCE = "https://raw.githubusercontent.com/StevenBlack/hosts/master/hosts"
raw = open(sys.argv[1], "rb").read() if len(sys.argv) > 1 else urllib.request.urlopen(SOURCE, timeout=60).read()

hosts = set()
for line in raw.decode("utf-8").splitlines():
    part = line.split("#")[0].split()
    if len(part) == 2 and part[0] == "0.0.0.0" and "." in part[1] and not part[1].replace(".", "").isdigit():
        hosts.add(part[1].lower())

def covered(host):  # a parent on the list already blocks it
    while "." in host:
        host = host.split(".", 1)[1]
        if host in hosts:
            return True
    return False

def fnv(text):
    value = 0xCBF29CE484222325
    for byte in text.encode():
        value = ((value ^ byte) * 0x100000001B3) & 0xFFFFFFFFFFFFFFFF
    return value - (1 << 64) if value >> 63 else value

keep = [h for h in hosts if not covered(h)]
if len(keep) < 30000:
    sys.exit("the list looks incomplete: %d" % len(keep))
values = sorted(set(map(fnv, keep)))
out = pathlib.Path(__file__).resolve().parent.parent / "app/src/main/assets/adhosts.bin"
out.write_bytes(struct.pack(">%dq" % len(values), *values))
print(len(hosts), "hosts ->", len(values), "entries,", out.stat().st_size, "bytes")
