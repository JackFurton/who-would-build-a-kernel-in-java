#define _GNU_SOURCE
#include <errno.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

static volatile sig_atomic_t caught_sig = 0;
static volatile sig_atomic_t caught_count = 0;
static volatile sig_atomic_t caught_info_ok = 0;
static volatile sig_atomic_t chld_count = 0;

static void info_handler(int sig, siginfo_t *info, void *ucontext) {
    (void)ucontext;
    caught_sig = sig;
    caught_count++;
    if (info != NULL && info->si_signo == sig && info->si_pid == getpid()) {
        caught_info_ok = 1;
    }
}

static void chld_handler(int sig) {
    (void)sig;
    chld_count++;
}

static void simple_handler(int sig) {
    caught_sig = sig;
    caught_count++;
}

static void check(int cond, const char *label) {
    if (!cond) {
        fprintf(stderr, "FAIL: %s (errno=%d)\n", label, errno);
        exit(1);
    }
}

int main(void) {
    /* 1. sigaction + SA_SIGINFO + raise() (tgkill) + oldact round-trip. */
    struct sigaction sa, old;
    memset(&sa, 0, sizeof(sa));
    sa.sa_sigaction = info_handler;
    sa.sa_flags = SA_SIGINFO;
    sigemptyset(&sa.sa_mask);
    check(sigaction(SIGUSR1, &sa, &old) == 0, "sigaction SIGUSR1");
    check(old.sa_handler == SIG_DFL, "oldact SIG_DFL");
    check(raise(SIGUSR1) == 0, "raise SIGUSR1");
    check(caught_sig == SIGUSR1 && caught_count == 1 && caught_info_ok == 1, "SA_SIGINFO delivered");
    printf("siginfo ok\n");

    /* 2. Cannot catch SIGKILL or SIGSTOP. */
    errno = 0;
    check(sigaction(SIGKILL, &sa, NULL) == -1 && errno == EINVAL, "cannot catch SIGKILL");
    errno = 0;
    check(sigaction(SIGSTOP, &sa, NULL) == -1 && errno == EINVAL, "cannot catch SIGSTOP");
    printf("uncatchable ok\n");

    /* 3. sigprocmask + sigpending: block, raise, inspect pending, unblock -> delivers immediately. */
    sigset_t set, pend, orig;
    sigemptyset(&set);
    sigaddset(&set, SIGUSR1);
    check(sigprocmask(SIG_BLOCK, &set, &orig) == 0, "block SIGUSR1");
    caught_count = 0;
    check(raise(SIGUSR1) == 0, "raise blocked SIGUSR1");
    check(caught_count == 0, "blocked signal not delivered yet");
    sigemptyset(&pend);
    check(sigpending(&pend) == 0, "sigpending");
    check(sigismember(&pend, SIGUSR1) == 1, "SIGUSR1 in pending");
    check(sigprocmask(SIG_SETMASK, &orig, NULL) == 0, "unblock SIGUSR1");
    check(caught_count == 1, "pending signal delivered on unblock");
    printf("mask pending ok\n");

    /* 4. SIG_IGN ignores SIGUSR2. */
    struct sigaction ign;
    memset(&ign, 0, sizeof(ign));
    ign.sa_handler = SIG_IGN;
    check(sigaction(SIGUSR2, &ign, NULL) == 0, "ignore SIGUSR2");
    check(raise(SIGUSR2) == 0, "raise ignored SIGUSR2");
    printf("ignore ok\n");

    /* 5. SA_RESETHAND: first SIGUSR2 caught, second terminates forked child with SIGUSR2. */
    pid_t pid = fork();
    check(pid >= 0, "fork resethand");
    if (pid == 0) {
        struct sigaction once;
        memset(&once, 0, sizeof(once));
        once.sa_handler = simple_handler;
        once.sa_flags = SA_RESETHAND;
        if (sigaction(SIGUSR2, &once, NULL) != 0) _exit(2);
        caught_count = 0;
        if (raise(SIGUSR2) != 0 || caught_count != 1) _exit(3);
        raise(SIGUSR2);
        _exit(4);
    }
    int status = 0;
    check(waitpid(pid, &status, 0) == pid, "waitpid resethand");
    check(WIFSIGNALED(status) && WTERMSIG(status) == SIGUSR2, "resethand killed by SIGUSR2");
    printf("resethand ok\n");

    /* 6. kill(child, SIGTERM) and kill(child, SIGKILL) -> WIFSIGNALED. */
    int sigs[2] = {SIGTERM, SIGKILL};
    for (int i = 0; i < 2; i++) {
        pid = fork();
        check(pid >= 0, "fork kill");
        if (pid == 0) {
            for (;;) {
                struct timespec ts = {1, 0};
                nanosleep(&ts, NULL);
            }
        }
        check(kill(pid, 0) == 0, "kill(pid, 0)");
        check(kill(pid, sigs[i]) == 0, "kill child");
        status = 0;
        check(waitpid(pid, &status, 0) == pid, "waitpid kill");
        check(WIFSIGNALED(status) && WTERMSIG(status) == sigs[i], "child killed by expected signal");
    }
    printf("kill ok\n");

    /* 7. SIGPIPE: default terminates child with SIGPIPE; SIG_IGN yields EPIPE. */
    pid = fork();
    check(pid >= 0, "fork sigpipe");
    if (pid == 0) {
        int pfd[2];
        if (pipe(pfd) != 0) _exit(2);
        close(pfd[0]);
        char b = 'x';
        ssize_t n = write(pfd[1], &b, 1);
        (void)n;
        _exit(3);
    }
    status = 0;
    check(waitpid(pid, &status, 0) == pid, "waitpid sigpipe");
    check(WIFSIGNALED(status) && WTERMSIG(status) == SIGPIPE, "default SIGPIPE");

    check(sigaction(SIGPIPE, &ign, NULL) == 0, "ignore SIGPIPE");
    int pfd[2];
    check(pipe(pfd) == 0, "pipe");
    close(pfd[0]);
    char b = 'x';
    errno = 0;
    check(write(pfd[1], &b, 1) == -1 && errno == EPIPE, "ignored SIGPIPE -> EPIPE");
    close(pfd[1]);
    printf("sigpipe ok\n");

    /* 8. SIGCHLD delivered on child exit. */
    struct sigaction chld;
    memset(&chld, 0, sizeof(chld));
    chld.sa_handler = chld_handler;
    chld.sa_flags = SA_RESTART;
    check(sigaction(SIGCHLD, &chld, NULL) == 0, "sigaction SIGCHLD");
    chld_count = 0;
    pid = fork();
    check(pid >= 0, "fork sigchld");
    if (pid == 0) {
        _exit(0);
    }
    check(waitpid(pid, &status, 0) == pid, "waitpid sigchld");
    check(WIFEXITED(status) && WEXITSTATUS(status) == 0, "sigchld child exited 0");
    /* Give a brief tick if SIGCHLD arrives right as waitpid finishes. */
    for (int i = 0; i < 50 && chld_count == 0; i++) {
        struct timespec ts = {0, 1000000};
        nanosleep(&ts, NULL);
    }
    check(chld_count >= 1, "SIGCHLD delivered");
    printf("sigchld ok\n");

    /* 9. SA_RESTART transparently restarts read() across a signal, while nanosleep returns EINTR. */
    struct sigaction restart_sa;
    memset(&restart_sa, 0, sizeof(restart_sa));
    restart_sa.sa_handler = simple_handler;
    restart_sa.sa_flags = SA_RESTART;
    check(sigaction(SIGUSR1, &restart_sa, NULL) == 0, "sigaction SA_RESTART");
    check(pipe(pfd) == 0, "pipe restart");
    caught_count = 0;
    pid = fork();
    check(pid >= 0, "fork restart");
    if (pid == 0) {
        close(pfd[0]);
        struct timespec ts = {0, 30000000};
        nanosleep(&ts, NULL);
        kill(getppid(), SIGUSR1);
        nanosleep(&ts, NULL);
        if (write(pfd[1], "ok", 2) != 2) _exit(2);
        close(pfd[1]);
        _exit(0);
    }
    close(pfd[1]);
    char buf[4] = {0};
    ssize_t got = read(pfd[0], buf, 2);
    check(got == 2 && memcmp(buf, "ok", 2) == 0, "SA_RESTART read");
    check(caught_count == 1, "SA_RESTART handler ran");
    close(pfd[0]);
    check(waitpid(pid, &status, 0) == pid, "waitpid restart");
    printf("restart ok\n");

    /* 10. nanosleep returns EINTR even when handler has SA_RESTART. */
    caught_count = 0;
    pid = fork();
    check(pid >= 0, "fork nanosleep");
    if (pid == 0) {
        struct timespec ts = {0, 30000000};
        nanosleep(&ts, NULL);
        kill(getppid(), SIGUSR1);
        _exit(0);
    }
    struct timespec req = {2, 0}, rem = {0, 0};
    errno = 0;
    check(nanosleep(&req, &rem) == -1 && errno == EINTR, "nanosleep EINTR");
    check(caught_count == 1, "nanosleep handler ran");
    check(rem.tv_sec > 0 || rem.tv_nsec > 0, "nanosleep remaining > 0");
    check(waitpid(pid, &status, 0) == pid, "waitpid nanosleep");
    printf("nanosleep eintr ok\n");

    return 0;
}
