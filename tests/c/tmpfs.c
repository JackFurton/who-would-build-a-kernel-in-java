#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

static void check(int cond, const char *label) {
    if (!cond) {
        fprintf(stderr, "FAIL: %s (errno=%d)\n", label, errno);
        exit(1);
    }
}

int main(void) {
    const char *root = "/tmp/duke-c-tmpfs-test";
    /* Clean up if a previous run on Linux left anything behind. */
    unlink("/tmp/duke-c-tmpfs-test/sub/moved.txt");
    unlink("/tmp/duke-c-tmpfs-test/a.txt");
    unlink("/tmp/duke-c-tmpfs-test/b.txt");
    rmdir("/tmp/duke-c-tmpfs-test/sub");
    rmdir(root);

    check(mkdir(root, 0755) == 0, "mkdir root");
    check(chdir(root) == 0, "chdir root");
    char cwd[128];
    check(getcwd(cwd, sizeof(cwd)) != NULL && strcmp(cwd, root) == 0, "getcwd");

    /* Create, O_EXCL, write, sparse lseek, ftruncate, O_APPEND. */
    int fd = open("a.txt", O_CREAT | O_EXCL | O_RDWR, 0644);
    check(fd >= 0, "open create a.txt");
    errno = 0;
    check(open("a.txt", O_CREAT | O_EXCL | O_RDWR, 0644) == -1 && errno == EEXIST, "O_EXCL EEXIST");
    check(write(fd, "hello", 5) == 5, "write hello");
    check(lseek(fd, 8, SEEK_SET) == 8, "lseek sparse");
    check(write(fd, "!", 1) == 1, "write tail");

    /* Second open sees live writes including zero-filled sparse hole. */
    int fd2 = open("a.txt", O_RDONLY);
    check(fd2 >= 0, "second open");
    char buf[32];
    memset(buf, '?', sizeof(buf));
    check(read(fd2, buf, sizeof(buf)) == 9, "read 9 bytes");
    check(memcmp(buf, "hello\0\0\0!", 9) == 0, "sparse zero hole");
    close(fd2);

    check(ftruncate(fd, 5) == 0, "ftruncate 5");
    struct stat st;
    check(fstat(fd, &st) == 0 && st.st_size == 5 && S_ISREG(st.st_mode), "fstat 5");

    /* Unlinked open file remains readable and writable until closed. */
    check(unlink("a.txt") == 0, "unlink a.txt");
    errno = 0;
    check(stat("a.txt", &st) == -1 && errno == ENOENT, "stat after unlink");
    check(lseek(fd, 0, SEEK_END) == 5, "lseek end on unlinked");
    check(write(fd, "!", 1) == 1, "write unlinked");
    check(lseek(fd, 0, SEEK_SET) == 0, "lseek 0 on unlinked");
    check(read(fd, buf, 16) == 6 && memcmp(buf, "hello!", 6) == 0, "read unlinked");
    close(fd);
    printf("file ops ok\n");

    /* O_APPEND + O_TRUNC + truncate(path). */
    fd = open("b.txt", O_CREAT | O_WRONLY | O_APPEND, 0644);
    check(fd >= 0, "open append");
    check(write(fd, "one", 3) == 3, "append one");
    check(lseek(fd, 0, SEEK_SET) == 0, "seek 0 before append");
    check(write(fd, "two", 3) == 3, "append two");
    close(fd);
    check(truncate("b.txt", 4) == 0, "truncate path to 4");
    fd = open("b.txt", O_RDONLY);
    check(fd >= 0 && read(fd, buf, 16) == 4 && memcmp(buf, "onet", 4) == 0, "read after truncate");
    close(fd);
    printf("append truncate ok\n");

    /* Nested dirs, readdir, rename, error cases, and cleanup. */
    check(mkdir("sub", 0755) == 0, "mkdir sub");
    DIR *d = opendir(".");
    check(d != NULL, "opendir");
    int saw_b = 0, saw_sub = 0;
    struct dirent *de;
    while ((de = readdir(d)) != NULL) {
        if (strcmp(de->d_name, "b.txt") == 0) saw_b = 1;
        if (strcmp(de->d_name, "sub") == 0) saw_sub = 1;
    }
    closedir(d);
    check(saw_b && saw_sub, "readdir saw b.txt and sub");

    errno = 0;
    check(rmdir(root) == -1 && errno == ENOTEMPTY, "rmdir non-empty");
    errno = 0;
    check(rename("b.txt", "sub") == -1 && errno == EISDIR, "rename file over dir");
    check(rename("b.txt", "sub/moved.txt") == 0, "rename into sub");
    check(stat("sub/moved.txt", &st) == 0 && st.st_size == 4, "stat moved");

    check(chdir("/") == 0, "chdir /");
    check(unlink("/tmp/duke-c-tmpfs-test/sub/moved.txt") == 0, "unlink moved");
    check(rmdir("/tmp/duke-c-tmpfs-test/sub") == 0, "rmdir sub");
    check(rmdir(root) == 0, "rmdir root");
    printf("dir rename ok\n");
    return 0;
}
