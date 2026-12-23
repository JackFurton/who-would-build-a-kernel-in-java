#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <string.h>
#include <sys/random.h>
#include <sys/stat.h>
#include <unistd.h>

static int hasEntry(const char *dirPath, const char *wanted) {
    DIR *d = opendir(dirPath);
    if (!d) {
        return 0;
    }
    int found = 0;
    struct dirent *e;
    while ((e = readdir(d)) != NULL) {
        if (strcmp(e->d_name, wanted) == 0) {
            found = 1;
            break;
        }
    }
    closedir(d);
    return found;
}

int main(void) {
    setvbuf(stdout, NULL, _IONBF, 0);

    // /dev/null
    int nullFd = open("/dev/null", O_RDWR | O_CREAT | O_TRUNC, 0666);
    struct stat st;
    fstat(nullFd, &st);
    char buf[256];
    ssize_t wn = write(nullFd, "hello", 5);
    ssize_t rn = read(nullFd, buf, sizeof buf);
    int excl = open("/dev/null", O_WRONLY | O_CREAT | O_EXCL, 0666);
    printf("dev/null: ischr=%d write=%zd read=%zd excl=%s\n",
            S_ISCHR(st.st_mode), wn, rn, excl < 0 ? strerror(errno) : "ok");
    close(nullFd);

    // /dev/zero
    int zeroFd = open("/dev/zero", O_RDONLY);
    memset(buf, 0x55, 64);
    ssize_t zn = read(zeroFd, buf, 64);
    int allZero = 1;
    for (int i = 0; i < 64; i++) {
        if (buf[i] != 0) {
            allZero = 0;
        }
    }
    fstat(zeroFd, &st);
    printf("dev/zero: ischr=%d read=%zd allZero=%d\n", S_ISCHR(st.st_mode), zn, allZero);
    close(zeroFd);

    // /dev/urandom and getrandom(2)
    int randFd = open("/dev/urandom", O_RDONLY);
    unsigned char r1[32], r2[32], r3[32];
    ssize_t n1 = read(randFd, r1, sizeof r1);
    ssize_t n2 = getrandom(r2, sizeof r2, 0);
    ssize_t n3 = getrandom(r3, sizeof r3, GRND_NONBLOCK);
    ssize_t bad = getrandom(r3, 8, 0xFF);
    int badErrno = errno;
    int nonZero = 0;
    for (int i = 0; i < 32; i++) {
        nonZero |= r1[i] | r2[i] | r3[i];
    }
    printf("random: urandom=%zd getrandom=%zd nonblock=%zd nonzero=%d distinct=%d bad=%s\n",
            n1, n2, n3, nonZero != 0,
            memcmp(r1, r2, 32) != 0 && memcmp(r2, r3, 32) != 0,
            bad < 0 ? strerror(badErrno) : "ok");
    close(randFd);

    // /proc/uptime and /proc/meminfo
    int upFd = open("/proc/uptime", O_RDONLY);
    ssize_t upN = read(upFd, buf, sizeof buf - 1);
    buf[upN > 0 ? upN : 0] = 0;
    double upA = -1, upB = -1;
    int parsed = sscanf(buf, "%lf %lf", &upA, &upB);
    int upWrite = open("/proc/uptime", O_WRONLY);
    printf("proc/uptime: parsed=%d nonneg=%d ro=%d\n", parsed, upA >= 0 && upB >= 0, upWrite < 0);
    close(upFd);

    int memFd = open("/proc/meminfo", O_RDONLY);
    ssize_t memN = read(memFd, buf, sizeof buf - 1);
    buf[memN > 0 ? memN : 0] = 0;
    printf("proc/meminfo: total=%d free=%d\n",
            strstr(buf, "MemTotal:") != NULL, strstr(buf, "MemFree:") != NULL);
    close(memFd);

    // Virtual directories + openat
    printf("dirs: dev=%d proc=%d\n",
            hasEntry("/dev", "null") && hasEntry("/dev", "zero") && hasEntry("/dev", "urandom"),
            hasEntry("/proc", "uptime") && hasEntry("/proc", "meminfo"));
    int devFd = open("/dev", O_RDONLY | O_DIRECTORY);
    int relFd = openat(devFd, "null", O_WRONLY);
    printf("openat /dev/null: write=%zd\n", write(relFd, "abcd", 4));
    close(relFd);
    close(devFd);
    return 0;
}
