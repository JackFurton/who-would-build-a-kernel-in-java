package duke.ktest;

import static duke.ktest.Assert.assertEquals;
import static duke.ktest.Assert.assertTrue;

import duke.kernel.user.SystemCalls;
import duke.ktest.UserModeTest.Code;
import duke.ktest.UserModeTest.Program;
import duke.rt.Magic;

/** Ring-3 syscall tests for AF_INET SOCK_DGRAM (UDP), SOCK_NONBLOCK, and poll(2). */
final class UdpSocketTest {

    private static final int SYS_SOCKET = 41;
    private static final int SYS_CONNECT = 42;
    private static final int SYS_ACCEPT = 43;
    private static final int SYS_SENDTO = 44;
    private static final int SYS_RECVFROM = 45;
    private static final int SYS_SHUTDOWN = 48;
    private static final int SYS_BIND = 49;
    private static final int SYS_LISTEN = 50;
    private static final int SYS_GETSOCKNAME = 51;
    private static final int SYS_GETPEERNAME = 52;

    private static final int AF_UNSPEC = 0;
    private static final int AF_INET = 2;
    private static final int SOCK_DGRAM = 2;
    private static final int SOCK_NONBLOCK = 04000;
    private static final int IPPROTO_UDP = 17;
    private static final int MSG_PEEK = 0x0002;
    private static final int MSG_DONTWAIT = 0x0040;
    private static final int POLLIN = 0x0001;
    private static final int POLLNVAL = 0x0020;

    private static final int EDESTADDRREQ = 89;
    private static final int EMSGSIZE = 90;
    private static final int EOPNOTSUPP = 95;
    private static final int EADDRINUSE = 98;
    private static final int ENOTCONN = 107;

    private static final int DATA_RESULTS = 0;
    private static final int ADDR_A = 256;
    private static final int ADDR_B = 272;
    private static final int ADDR_SRC = 288;
    private static final int ADDR_UNSPEC = 304;
    private static final int LEN_SLOT = 320;
    private static final int POLLFDS = 336;
    private static final int TX_BUF = 512;
    private static final int RX_BUF1 = 640;
    private static final int RX_BUF2 = 768;

    private static void pokeSockaddrIn(Program p, int offset, int ip, int port) {
        long base = p.kernelView(offset);
        Magic.pokeShort(base, (short) AF_INET);
        Magic.pokeByte(base + 2, (byte) (port >>> 8));
        Magic.pokeByte(base + 3, (byte) port);
        Magic.pokeByte(base + 4, (byte) (ip >>> 24));
        Magic.pokeByte(base + 5, (byte) (ip >>> 16));
        Magic.pokeByte(base + 6, (byte) (ip >>> 8));
        Magic.pokeByte(base + 7, (byte) ip);
    }

    private static void pokeBytes(Program p, int offset, String s) {
        long base = p.kernelView(offset);
        for (int i = 0; i < s.length(); i++) {
            Magic.pokeByte(base + i, (byte) s.charAt(i));
        }
    }

    private static void pokeInt(Program p, int offset, int value) {
        Magic.pokeInt(p.kernelView(offset), value);
    }

    private static long peekLong(byte[] page, int offset) {
        long v = 0;
        for (int i = 7; i >= 0; i--) {
            v = v << 8 | page[offset + i] & 0xFF;
        }
        return v;
    }

    private static int peekShort(byte[] page, int offset) {
        return page[offset] & 0xFF | (page[offset + 1] & 0xFF) << 8;
    }

    private static int peekBe16(byte[] page, int offset) {
        return (page[offset] & 0xFF) << 8 | page[offset + 1] & 0xFF;
    }

    private static String peekAscii(byte[] page, int offset, int len) {
        StringBuilder sb = new StringBuilder(len);
        for (int i = 0; i < len; i++) {
            sb.append((char) (page[offset + i] & 0xFF));
        }
        return sb.toString();
    }

    static void testSendtoRecvfromPeekNonblockAndPoll() throws InterruptedException {
        Program p = new Program();
        Code c = new Code();
        int r = 0;
        int portA = 19101;
        int portB = 19102;
        int loopback = 127 << 24 | 1;
        pokeSockaddrIn(p, ADDR_A, loopback, portA);
        pokeSockaddrIn(p, ADDR_B, loopback, portB);
        pokeInt(p, LEN_SLOT, 16);
        pokeBytes(p, TX_BUF, "hello udp!");

        // pollfd[0] = {fd=3, events=POLLIN}, pollfd[1] = {fd=99, events=POLLIN}
        pokeInt(p, POLLFDS, 3);
        Magic.pokeShort(p.kernelView(POLLFDS + 4), (short) POLLIN);
        pokeInt(p, POLLFDS + 8, 99);
        Magic.pokeShort(p.kernelView(POLLFDS + 12), (short) POLLIN);

        // fd 3: server UDP socket (SOCK_NONBLOCK), bound to 127.0.0.1:portA
        int fdA = r++;
        c.call(SYS_SOCKET, AF_INET, SOCK_DGRAM | SOCK_NONBLOCK, IPPROTO_UDP, p.data + 8L * fdA);
        int bindA = r++;
        c.call(SYS_BIND, 3, p.data + ADDR_A, 16, p.data + 8L * bindA);
        // Non-blocking recvfrom on empty queue returns -EAGAIN
        int emptyRecv = r++;
        c.call6(SYS_RECVFROM, 3, p.data + RX_BUF1, 64, 0, 0, 0, p.data + 8L * emptyRecv);
        // poll(fd 3, timeout=0) on empty queue returns 0
        int pollEmpty = r++;
        c.call(SystemCalls.POLL, p.data + POLLFDS, 1, 0, p.data + 8L * pollEmpty);

        // fd 4: client UDP socket bound to 127.0.0.1:portB
        int fdB = r++;
        c.call(SYS_SOCKET, AF_INET, SOCK_DGRAM, 0, p.data + 8L * fdB);
        int bindB = r++;
        c.call(SYS_BIND, 4, p.data + ADDR_B, 16, p.data + 8L * bindB);
        // Client sends "hello udp!" to server
        int sent = r++;
        c.call6(SYS_SENDTO, 4, p.data + TX_BUF, 10, 0, p.data + ADDR_A, 16, p.data + 8L * sent);
        // poll(fd 3 + invalid fd 99, timeout=500ms) wakes with POLLIN on fd 3 and POLLNVAL on fd 99
        int pollReady = r++;
        c.call(SystemCalls.POLL, p.data + POLLFDS, 2, 500, p.data + 8L * pollReady);
        // MSG_PEEK reads without consuming
        int peeked = r++;
        c.call6(SYS_RECVFROM, 3, p.data + RX_BUF1, 64, MSG_PEEK, 0, 0, p.data + 8L * peeked);
        // Regular recvfrom consumes and populates source sockaddr_in
        int recvd = r++;
        c.call6(SYS_RECVFROM, 3, p.data + RX_BUF2, 64, 0, p.data + ADDR_SRC, p.data + LEN_SLOT, p.data + 8L * recvd);
        // Queue is empty again -> MSG_DONTWAIT returns -EAGAIN
        int afterRecv = r++;
        c.call6(SYS_RECVFROM, 3, p.data + RX_BUF1, 64, MSG_DONTWAIT, 0, 0, p.data + 8L * afterRecv);

        c.call(SystemCalls.CLOSE, 3, 0, 0, p.data + 8L * (r++));
        c.call(SystemCalls.CLOSE, 4, 0, 0, p.data + 8L * (r++));

        long[] status = new long[1];
        byte[] page = p.startAndCollect(c.park(p.data), null, status);
        assertEquals(0L, status[0], "exit status");
        assertEquals(3L, peekLong(page, 8 * fdA), "fdA");
        assertEquals(0L, peekLong(page, 8 * bindA), "bindA");
        assertEquals(-SystemCalls.EAGAIN, peekLong(page, 8 * emptyRecv), "empty recv -> EAGAIN");
        assertEquals(0L, peekLong(page, 8 * pollEmpty), "poll empty -> 0");
        assertEquals(4L, peekLong(page, 8 * fdB), "fdB");
        assertEquals(0L, peekLong(page, 8 * bindB), "bindB");
        assertEquals(10L, peekLong(page, 8 * sent), "sendto bytes");
        assertEquals(2L, peekLong(page, 8 * pollReady), "poll ready count (fd 3 + invalid fd 99)");
        assertEquals(POLLIN, peekShort(page, POLLFDS + 6), "fd 3 revents POLLIN");
        assertEquals(POLLNVAL, peekShort(page, POLLFDS + 14), "fd 99 revents POLLNVAL");
        assertEquals(10L, peekLong(page, 8 * peeked), "MSG_PEEK bytes");
        assertEquals("hello udp!", peekAscii(page, RX_BUF1, 10), "peeked payload");
        assertEquals(10L, peekLong(page, 8 * recvd), "recvfrom bytes");
        assertEquals("hello udp!", peekAscii(page, RX_BUF2, 10), "received payload");
        assertEquals(AF_INET, peekShort(page, ADDR_SRC), "src family");
        assertEquals(portB, peekBe16(page, ADDR_SRC + 2), "src port");
        assertEquals(-SystemCalls.EAGAIN, peekLong(page, 8 * afterRecv), "empty after recv -> EAGAIN");
    }

    static void testConnectedUdpErrorsAndDisconnect() throws InterruptedException {
        Program p = new Program();
        Code c = new Code();
        int r = 0;
        int portServer = 19103;
        int loopback = 127 << 24 | 1;
        pokeSockaddrIn(p, ADDR_A, loopback, portServer);
        pokeInt(p, LEN_SLOT, 16);
        pokeBytes(p, TX_BUF, "connected!");
        // AF_UNSPEC sockaddr (already zeroed)

        // fd 3: server bound to portServer
        int fdServer = r++;
        c.call(SYS_SOCKET, AF_INET, SOCK_DGRAM, 0, p.data + 8L * fdServer);
        int bindServer = r++;
        c.call(SYS_BIND, 3, p.data + ADDR_A, 16, p.data + 8L * bindServer);
        // fd 4: second socket binding same port -> EADDRINUSE
        int fdDup = r++;
        c.call(SYS_SOCKET, AF_INET, SOCK_DGRAM, 0, p.data + 8L * fdDup);
        int bindDup = r++;
        c.call(SYS_BIND, 4, p.data + ADDR_A, 16, p.data + 8L * bindDup);
        // Error checks on unconnected UDP socket fd 4
        int listenErr = r++;
        c.call(SYS_LISTEN, 4, 1, 0, p.data + 8L * listenErr);
        int acceptErr = r++;
        c.call(SYS_ACCEPT, 4, 0, 0, p.data + 8L * acceptErr);
        int writeUnconn = r++;
        c.call(SystemCalls.WRITE, 4, p.data + TX_BUF, 10, p.data + 8L * writeUnconn);
        int peerUnconn = r++;
        c.call(SYS_GETPEERNAME, 4, p.data + ADDR_SRC, p.data + LEN_SLOT, p.data + 8L * peerUnconn);
        int shutUnconn = r++;
        c.call(SYS_SHUTDOWN, 4, 0, 0, p.data + 8L * shutUnconn);
        int tooBig = r++;
        c.call6(SYS_SENDTO, 4, p.data + TX_BUF, 2000, 0, p.data + ADDR_A, 16, p.data + 8L * tooBig);

        // Connect fd 4 to server (auto-binds ephemeral port), write(), read on server, check getpeername, disconnect
        int conn = r++;
        c.call(SYS_CONNECT, 4, p.data + ADDR_A, 16, p.data + 8L * conn);
        int sockName = r++;
        c.call(SYS_GETSOCKNAME, 4, p.data + ADDR_B, p.data + LEN_SLOT, p.data + 8L * sockName);
        int peerConn = r++;
        c.call(SYS_GETPEERNAME, 4, p.data + ADDR_SRC, p.data + LEN_SLOT, p.data + 8L * peerConn);
        int wrote = r++;
        c.call(SystemCalls.WRITE, 4, p.data + TX_BUF, 10, p.data + 8L * wrote);
        int readServer = r++;
        c.call(SystemCalls.READ, 3, p.data + RX_BUF1, 64, p.data + 8L * readServer);
        int disconn = r++;
        c.call(SYS_CONNECT, 4, p.data + ADDR_UNSPEC, 16, p.data + 8L * disconn);
        int peerAfter = r++;
        c.call(SYS_GETPEERNAME, 4, p.data + ADDR_SRC, p.data + LEN_SLOT, p.data + 8L * peerAfter);

        c.call(SystemCalls.CLOSE, 3, 0, 0, p.data + 8L * (r++));
        c.call(SystemCalls.CLOSE, 4, 0, 0, p.data + 8L * (r++));

        long[] status = new long[1];
        byte[] page = p.startAndCollect(c.park(p.data), null, status);
        assertEquals(0L, status[0], "exit status");
        assertEquals(0L, peekLong(page, 8 * bindServer), "bind server");
        assertEquals(-EADDRINUSE, peekLong(page, 8 * bindDup), "duplicate port -> EADDRINUSE");
        assertEquals(-EOPNOTSUPP, peekLong(page, 8 * listenErr), "listen on UDP -> EOPNOTSUPP");
        assertEquals(-EOPNOTSUPP, peekLong(page, 8 * acceptErr), "accept on UDP -> EOPNOTSUPP");
        assertEquals(-EDESTADDRREQ, peekLong(page, 8 * writeUnconn), "write unconnected -> EDESTADDRREQ");
        assertEquals(-ENOTCONN, peekLong(page, 8 * peerUnconn), "getpeername unconnected -> ENOTCONN");
        assertEquals(-ENOTCONN, peekLong(page, 8 * shutUnconn), "shutdown unconnected -> ENOTCONN");
        assertEquals(-EMSGSIZE, peekLong(page, 8 * tooBig), "oversized datagram -> EMSGSIZE");
        assertEquals(0L, peekLong(page, 8 * conn), "connect UDP");
        assertEquals(0L, peekLong(page, 8 * sockName), "getsockname after auto-bind");
        assertTrue(peekBe16(page, ADDR_B + 2) >= 49152, "ephemeral port assigned");
        assertEquals(0L, peekLong(page, 8 * peerConn), "getpeername connected");
        assertEquals(portServer, peekBe16(page, ADDR_SRC + 2), "peer port matches");
        assertEquals(10L, peekLong(page, 8 * wrote), "connected write bytes");
        assertEquals(10L, peekLong(page, 8 * readServer), "server read bytes");
        assertEquals("connected!", peekAscii(page, RX_BUF1, 10), "connected payload");
        assertEquals(0L, peekLong(page, 8 * disconn), "AF_UNSPEC disconnect");
        assertEquals(-ENOTCONN, peekLong(page, 8 * peerAfter), "getpeername after disconnect -> ENOTCONN");
    }
}
