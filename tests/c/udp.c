#define _GNU_SOURCE
#include <arpa/inet.h>
#include <errno.h>
#include <netinet/in.h>
#include <poll.h>
#include <stdio.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/wait.h>
#include <unistd.h>

static const char *outcome(int result) {
    return result == 0 ? "ok" : strerror(errno);
}

// Binds a UDP socket on 127.0.0.1 and forks a child that talks back via sendto/recvfrom, poll,
// MSG_PEEK, connected send/recv, SOCK_NONBLOCK/EAGAIN, and AF_UNSPEC disconnect.
int main(void) {
    setvbuf(stdout, NULL, _IONBF, 0);
    int server = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
    int one = 1;
    printf("SO_REUSEADDR: %s\n", outcome(setsockopt(server, SOL_SOCKET, SO_REUSEADDR, &one, sizeof one)));
    struct sockaddr_in addr = {.sin_family = AF_INET, .sin_addr.s_addr = htonl(INADDR_LOOPBACK)};
    printf("bind: %s\n", outcome(bind(server, (struct sockaddr *) &addr, sizeof addr)));
    socklen_t len = sizeof addr;
    getsockname(server, (struct sockaddr *) &addr, &len);
    printf("bound to %s, %s port\n", inet_ntoa(addr.sin_addr), addr.sin_port != 0 ? "a free" : "no");

    char buf[128];
    printf("nonblock empty recv: %s\n", recvfrom(server, buf, sizeof buf, 0, NULL, NULL) < 0 ? strerror(errno) : "ok");
    struct pollfd pfd = {.fd = server, .events = POLLIN};
    printf("poll empty: %d\n", poll(&pfd, 1, 0));

    pid_t child = fork();
    if (child == 0) {
        int client = socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP);
        const char *msg1 = "ping over udp";
        sendto(client, msg1, strlen(msg1), MSG_NOSIGNAL, (struct sockaddr *) &addr, sizeof addr);

        struct pollfd cpfd = {.fd = client, .events = POLLIN};
        int ready = poll(&cpfd, 1, 2000);
        printf("child poll: ready=%d pollin=%d\n", ready, (cpfd.revents & POLLIN) != 0);

        struct sockaddr_in from;
        socklen_t fromLen = sizeof from;
        ssize_t n = recvfrom(client, buf, sizeof buf - 1, MSG_PEEK, (struct sockaddr *) &from, &fromLen);
        buf[n > 0 ? n : 0] = 0;
        printf("child peeked: %s (from %s, %s port)\n", buf, inet_ntoa(from.sin_addr),
                from.sin_port == addr.sin_port ? "the server's" : "some other");

        fromLen = sizeof from;
        n = recvfrom(client, buf, sizeof buf - 1, 0, (struct sockaddr *) &from, &fromLen);
        buf[n > 0 ? n : 0] = 0;
        printf("child got: %s\n", buf);

        printf("child connect: %s\n", outcome(connect(client, (struct sockaddr *) &addr, sizeof addr)));
        struct sockaddr_in peer;
        socklen_t peerLen = sizeof peer;
        getpeername(client, (struct sockaddr *) &peer, &peerLen);
        printf("child peer: %s, %s port\n", inet_ntoa(peer.sin_addr),
                peer.sin_port == addr.sin_port ? "the server's" : "some other");
        const char *msg2 = "connected udp";
        write(client, msg2, strlen(msg2));
        n = read(client, buf, sizeof buf - 1);
        buf[n > 0 ? n : 0] = 0;
        printf("child connected got: %s\n", buf);

        struct sockaddr_in unspec = {.sin_family = AF_UNSPEC};
        printf("child disconnect: %s\n", outcome(connect(client, (struct sockaddr *) &unspec, sizeof unspec)));
        printf("child peer after disconnect: %s\n", outcome(getpeername(client, (struct sockaddr *) &peer, &peerLen)));
        close(client);
        _exit(0);
    }

    struct sockaddr_in clientAddr;
    socklen_t clientLen = sizeof clientAddr;
    pfd.revents = 0;
    int ready = poll(&pfd, 1, 2000);
    ssize_t n = recvfrom(server, buf, sizeof buf - 1, 0, (struct sockaddr *) &clientAddr, &clientLen);
    buf[n > 0 ? n : 0] = 0;
    printf("parent poll=%d got: %s (from %s, addrlen %u)\n", ready, buf, inet_ntoa(clientAddr.sin_addr), clientLen);
    const char *reply1 = "pong over udp";
    sendto(server, reply1, strlen(reply1), 0, (struct sockaddr *) &clientAddr, clientLen);

    pfd.revents = 0;
    poll(&pfd, 1, 2000);
    n = recvfrom(server, buf, sizeof buf - 1, 0, (struct sockaddr *) &clientAddr, &clientLen);
    buf[n > 0 ? n : 0] = 0;
    printf("parent got connected: %s\n", buf);
    const char *reply2 = "connected pong";
    sendto(server, reply2, strlen(reply2), 0, (struct sockaddr *) &clientAddr, clientLen);

    int status;
    waitpid(child, &status, 0);
    printf("child exited with %d\n", WEXITSTATUS(status));

    int dup = socket(AF_INET, SOCK_DGRAM, 0);
    printf("bind taken port: %s\n", outcome(bind(dup, (struct sockaddr *) &addr, sizeof addr)));
    printf("listen on udp: %s\n", outcome(listen(dup, 1)));
    printf("accept on udp: %s\n", accept(dup, NULL, NULL) < 0 ? strerror(errno) : "ok");
    printf("send unconnected: %s\n", send(dup, "x", 1, 0) < 0 ? strerror(errno) : "ok");
    printf("getpeername unconnected: %s\n", outcome(getpeername(dup, (struct sockaddr *) &clientAddr, &clientLen)));
    printf("shutdown unconnected: %s\n", outcome(shutdown(dup, SHUT_RD)));
    static char huge[70000];
    printf("oversized sendto: %s\n", sendto(dup, huge, sizeof huge, 0, (struct sockaddr *) &addr, sizeof addr) < 0
            ? strerror(errno) : "ok");
    struct pollfd bad = {.fd = 99, .events = POLLIN};
    int badReady = poll(&bad, 1, 0);
    printf("poll invalid fd: ready=%d pollnval=%d\n", badReady, (bad.revents & POLLNVAL) != 0);
    close(dup);
    close(server);
    return 0;
}
