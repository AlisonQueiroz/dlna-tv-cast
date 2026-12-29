#include <fcntl.h>
#include <unistd.h>
#include <errno.h>
__attribute__((visibility("hidden"))) unsigned long getauxval(unsigned long type) {
    unsigned long v[2], r = 0; int fd = open("/proc/self/auxv", O_RDONLY | O_CLOEXEC), ok = 0;
    if (fd >= 0) {
        while (read(fd, v, sizeof v) == sizeof v && v[0]) if (v[0] == type) { r = v[1]; ok = 1; break; }
        close(fd);
    }
    if (!ok) errno = ENOENT;
    return r;
}
