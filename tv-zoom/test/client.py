# client.py <host> <jpeg>... : hello, one `show` per picture, 60 moves, bad input.
import socket, sys, math, time
class Z:
    def __init__(s, host):
        s.k = socket.create_connection((host, 8127), 5); s.k.setsockopt(6, 1, 1); s.k.settimeout(20); s.f = s.k.makefile("rb")
    def c(s, line, body=b""):
        t = time.time(); s.k.sendall(line.encode() + b"\n" + body); r = s.f.readline().decode().strip(); return r, round((time.time() - t) * 1000)
if __name__ == "__main__":
    z = Z(sys.argv[1]); print(z.c("hello"))
    for p in sys.argv[2:]:
        b = open(p, "rb").read(); print(p, z.c("show %d 100 1920 1080" % len(b), b))
    T = [z.c("view %d %d %d" % (200 + 100 * math.sin(i / 9.5), 1920 + 500 * math.cos(i / 9.5), 1080 + 300 * math.sin(i / 9.5))) for i in range(60)]
    print("view", set(r for r, _ in T), "ms", sorted(t for _, t in T)[::10])
    print("not a jpeg", z.c("show 4 100 1920 1080", b"abcd")); print("bad view", z.c("view 1 x")); print("back", z.c("view 100 0 0"))
    V = [z.c("video %d %d 960 540 0 0 1920 1080" % (480 + 8 * i, 270 + 4 * i)) for i in range(-40, 40)]
    print("video", set(r for r, _ in V), "ms", sorted(t for _, t in V)[::16]); print("bad window", z.c("video 0 0 1 1 0 0 1 1")); print("whole", z.c("video whole"))
