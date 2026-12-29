# slots.py <host> <slot>=<picture.raw>... : loads each picture into its slot, then switches between them.
import sys, time
from client import Z
SIZE = 3840 * 2160 * 3; PART = 2 << 20
z = Z(sys.argv[1]); print(z.c("hello"), z.c("reset"))
def load(slot, data):
    t = time.time()
    for o in range(0, SIZE, PART):
        b = data[o:o + PART]; r, _ = z.c("load %d %d %d" % (slot, o, len(b)), b)
        if r != "ok": return r
    return "ok %d ms" % ((time.time() - t) * 1000)
pictures = {}
for a in sys.argv[2:]:
    s, f = a.split("="); pictures[int(s)] = open(f, "rb").read()
for s, d in pictures.items():
    print("load", s, load(s, d))
    print("flip", s, z.c("flip %d 100 1920 1080" % s))
ok = [s for s in pictures if z.c("flip %d 100 1920 1080" % s)[0] == "ok"]
T = [z.c("flip %d 100 1920 1080" % ok[i % len(ok)]) for i in range(60)]
print("60 flips", set(r for r, _ in T), "ms", sorted(t for _, t in T)[::10])
print("on screen", load(ok[59 % len(ok)], pictures[ok[0]]), "| zoomed flip", z.c("flip %d 250 1000 700" % ok[0]), "| move", z.c("view 200 1920 1080"), "| back", z.c("flip %d 100 1920 1080" % ok[1]))
print("bad", z.c("flip 4 100 1 1"), z.c("load 1 4096 4", b"abcd"))
