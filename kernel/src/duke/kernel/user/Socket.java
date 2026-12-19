package duke.kernel.user;

import duke.kernel.net.Ipv4;
import duke.kernel.net.Network;
import duke.kernel.net.Tcp;
import duke.kernel.net.Udp;
import duke.rt.Magic;
import duke.rt.Tib;
import java.util.ArrayDeque;

/**
 * An AF_INET stream (TCP) or datagram (UDP) socket.
 *
 * <p>For stream sockets, the port from bind is only taken at listen, since TCP has listeners and
 * connections but nothing bound in between. For datagram sockets, bind claims the UDP port at once
 * (or sendto/connect claims an ephemeral port), and incoming datagrams queue until read.
 *
 * <p>Like a pipe, whoever makes one holds a reference until descriptors hold it instead, and the
 * last descriptor to go closes the connection, listener, or UDP binding.
 */
final class Socket extends OpenFile {

    static final int AF_UNSPEC = 0;
    static final int AF_INET = 2;
    static final int SOCK_STREAM = 1;
    static final int SOCK_DGRAM = 2;
    static final int SOCKADDR_IN_BYTES = 16;
    static final int MODE_SOCKET = 0140777;
    // Linux's errno numbers, which Tcp's are too.
    static final int ENOTSOCK = 88;
    static final int EDESTADDRREQ = 89;
    static final int EMSGSIZE = 90;
    static final int ENOPROTOOPT = 92;
    static final int EPROTONOSUPPORT = 93;
    static final int EOPNOTSUPP = 95;
    static final int EAFNOSUPPORT = 97;
    static final int EADDRINUSE = 98;
    static final int EADDRNOTAVAIL = 99;
    static final int EISCONN = 106;
    static final int ENOTCONN = 107;
    // What a stream read or write moves at once, through a kernel buffer.
    private static final int CHUNK = 16384;
    // Bounded per-socket UDP receive queue so a flood cannot exhaust the kernel heap.
    private static final int MAX_DATAGRAMS = 64;
    private static final long POLL_MILLIS = 10;

    static {
        Tcp.setInterrupt(Process::killedHere);
    }

    private record Datagram(int source, int sourcePort, byte[] data) {}

    private final boolean datagram;
    private final boolean nonBlocking;
    private int references = 1;
    private boolean closed;
    private int boundAddress;
    private int boundPort;
    private boolean udpBound;
    private boolean connected;
    private int peerAddress;
    private int peerPort;
    private final ArrayDeque<Datagram> datagrams;
    private Tcp.Listener listener;
    private Tcp.Connection connection;
    private boolean readShut;
    private boolean writeShut;

    Socket(boolean datagram, boolean nonBlocking) {
        this.datagram = datagram;
        this.nonBlocking = nonBlocking;
        this.datagrams = datagram ? new ArrayDeque<>() : null;
    }

    private Socket(Tcp.Connection connection) {
        this.datagram = false;
        this.nonBlocking = false;
        this.datagrams = null;
        this.connection = connection;
    }

    boolean isDatagram() {
        return datagram;
    }

    @Override
    long read(long buffer, long count) {
        if (datagram) {
            return recvDatagram(buffer, count, false, false, null);
        }
        Tcp.Connection c = connection;
        if (c == null) {
            return -ENOTCONN;
        }
        if (count == 0 || readShut) {
            return 0;
        }
        byte[] chunk = new byte[(int) Math.min(count, CHUNK)];
        int n = c.read(chunk, 0, chunk.length);
        if (n <= 0) {
            return n;
        }
        return SystemCalls.putBytes(buffer, chunk, 0, n) ? n : -SystemCalls.EFAULT;
    }

    @Override
    long write(long buffer, long count) {
        if (datagram) {
            return sendDatagram(buffer, count, false, 0, 0);
        }
        Tcp.Connection c = connection;
        if (c == null) {
            return -ENOTCONN;
        }
        byte[] chunk = new byte[(int) Math.min(count, CHUNK)];
        long done = 0;
        while (done < count) {
            int n = (int) Math.min(chunk.length, count - done);
            if (Magic.copyUserMemory(Magic.addressOf(chunk) + Tib.ARRAY_DATA, buffer + done, n) != 0) {
                return done > 0 ? done : -SystemCalls.EFAULT;
            }
            int written = c.write(chunk, 0, n);
            if (written < 0) {
                return done > 0 ? done : written;
            }
            done += written;
            if (written < n) {
                break;
            }
        }
        return done;
    }

    @Override
    int mode() {
        return MODE_SOCKET;
    }

    @Override
    int pollEvents(int events) {
        if (datagram) {
            synchronized (this) {
                int ready = 0;
                if (!datagrams.isEmpty() || readShut) {
                    ready |= events & POLLIN;
                }
                if (!writeShut) {
                    ready |= events & POLLOUT;
                }
                return ready;
            }
        }
        Tcp.Connection c;
        Tcp.Listener l;
        boolean rShut;
        synchronized (this) {
            c = connection;
            l = listener;
            rShut = readShut;
        }
        int ready = 0;
        if (c != null) {
            if (rShut || c.readable()) {
                ready |= events & POLLIN;
            }
            ready |= events & POLLOUT;
        } else if (l != null) {
            if (l.readable()) {
                ready |= events & POLLIN;
            }
        }
        return ready;
    }

    @Override
    synchronized void retain() {
        references++;
    }

    @Override
    void release() {
        int portToUnbind = 0;
        synchronized (this) {
            if (--references > 0) {
                return;
            }
            closed = true;
            if (udpBound) {
                portToUnbind = boundPort;
                udpBound = false;
            }
            notifyAll();
        }
        if (portToUnbind != 0) {
            Udp.unbind(portToUnbind);
        }
        if (connection != null) {
            connection.close();
        }
        if (listener != null) {
            listener.close();
        }
    }

    synchronized long bind(int address, int port) {
        if (datagram) {
            if (udpBound) {
                return -SystemCalls.EINVAL;
            }
            if (address != 0 && !Ipv4.loopback(address) && address != Network.address()) {
                return -EADDRNOTAVAIL;
            }
            if (port == 0) {
                int assigned = Udp.bindEphemeral(this::receiveDatagram);
                if (assigned < 0) {
                    return -EADDRINUSE;
                }
                boundAddress = address;
                boundPort = assigned;
                udpBound = true;
                return 0;
            }
            if (!Udp.bind(port, this::receiveDatagram)) {
                return -EADDRINUSE;
            }
            boundAddress = address;
            boundPort = port;
            udpBound = true;
            return 0;
        }
        if (connection != null || listener != null || boundPort != 0) {
            return -SystemCalls.EINVAL;
        }
        if (address != 0 && !Ipv4.loopback(address) && address != Network.address()) {
            return -EADDRNOTAVAIL;
        }
        boundAddress = address;
        boundPort = port;
        return 0;
    }

    /** The backlog is TCP's own, whatever the caller asks for. */
    synchronized long listen() {
        if (datagram) {
            return -EOPNOTSUPP;
        }
        if (connection != null) {
            return -SystemCalls.EINVAL;
        }
        if (listener == null) {
            listener = Tcp.listen(boundPort);
            if (listener == null) {
                return -EADDRINUSE;
            }
        }
        return 0;
    }

    /** The new connection's socket, or null with {@code error[0]} set. */
    Socket accept(int[] error) {
        if (datagram) {
            error[0] = -EOPNOTSUPP;
            return null;
        }
        Tcp.Listener l;
        synchronized (this) {
            l = listener;
        }
        if (l == null) {
            error[0] = -SystemCalls.EINVAL;
            return null;
        }
        Tcp.Connection accepted = l.accept();
        if (accepted == null) {
            error[0] = -SystemCalls.EINTR;
            return null;
        }
        return new Socket(accepted);
    }

    long connect(int address, int port) {
        if (datagram) {
            if (port <= 0 || port > 65535) {
                return -SystemCalls.EINVAL;
            }
            synchronized (this) {
                long err = ensureUdpBound();
                if (err < 0) {
                    return err;
                }
                peerAddress = address == 0 ? Ipv4.address(127, 0, 0, 1) : address;
                peerPort = port;
                connected = true;
                return 0;
            }
        }
        Tcp.Connection c;
        synchronized (this) {
            if (connection != null) {
                return -EISCONN;
            }
            if (listener != null) {
                return -SystemCalls.EINVAL;
            }
            c = new Tcp.Connection();
            connection = c;
        }
        int result = c.connect(address, port);
        if (result < 0) {
            synchronized (this) {
                // A refused or timed out connection can be tried again, as on Linux.
                connection = null;
            }
        }
        return result;
    }

    synchronized long disconnect() {
        if (!datagram) {
            return -EAFNOSUPPORT;
        }
        connected = false;
        peerAddress = 0;
        peerPort = 0;
        return 0;
    }

    long sendDatagram(long buffer, long count, boolean hasDest, int destIp, int destPort) {
        if (count < 0) {
            return -SystemCalls.EINVAL;
        }
        if (count > Udp.MAX_PAYLOAD) {
            return -EMSGSIZE;
        }
        int srcPort;
        synchronized (this) {
            if (writeShut) {
                return -Tcp.EPIPE;
            }
            if (!hasDest) {
                if (!connected) {
                    return -EDESTADDRREQ;
                }
                destIp = peerAddress;
                destPort = peerPort;
            } else if (destIp == 0) {
                destIp = Ipv4.address(127, 0, 0, 1);
            }
            if (destPort <= 0 || destPort > 65535) {
                return -SystemCalls.EINVAL;
            }
            long err = ensureUdpBound();
            if (err < 0) {
                return err;
            }
            srcPort = boundPort;
        }
        byte[] payload = new byte[(int) count];
        if (count > 0 && Magic.copyUserMemory(Magic.addressOf(payload) + Tib.ARRAY_DATA, buffer, (int) count) != 0) {
            return -SystemCalls.EFAULT;
        }
        if (!Network.up() && !Ipv4.loopback(destIp)) {
            return -Tcp.ENETUNREACH;
        }
        if (!Udp.send(destIp, srcPort, destPort, payload)) {
            return -Tcp.EHOSTUNREACH;
        }
        return count;
    }

    long recvDatagram(long buffer, long count, boolean dontWait, boolean peek, int[] srcOut) {
        if (count < 0) {
            return -SystemCalls.EINVAL;
        }
        Datagram got;
        while (true) {
            synchronized (this) {
                if (!datagrams.isEmpty()) {
                    got = peek ? datagrams.peekFirst() : datagrams.removeFirst();
                    break;
                }
                if (readShut) {
                    return 0;
                }
                if (nonBlocking || dontWait) {
                    return -SystemCalls.EAGAIN;
                }
            }
            if (Process.killedHere()) {
                return -Tcp.EINTR;
            }
            if (!Network.poll()) {
                synchronized (this) {
                    if (datagrams.isEmpty() && !readShut && !closed) {
                        try {
                            wait(POLL_MILLIS);
                        } catch (InterruptedException e) {
                            return -Tcp.EINTR;
                        }
                    }
                }
            }
        }
        int n = (int) Math.min(count, got.data.length);
        if (n > 0 && !SystemCalls.putBytes(buffer, got.data, 0, n)) {
            return -SystemCalls.EFAULT;
        }
        if (srcOut != null) {
            srcOut[0] = got.source;
            srcOut[1] = got.sourcePort;
        }
        return n;
    }

    private long ensureUdpBound() {
        if (udpBound) {
            return 0;
        }
        int assigned = Udp.bindEphemeral(this::receiveDatagram);
        if (assigned < 0) {
            return -EADDRINUSE;
        }
        boundPort = assigned;
        udpBound = true;
        return 0;
    }

    // Runs on whichever thread polled the frame, so never blocks or calls back into Network.
    private synchronized void receiveDatagram(int source, int sourcePort, byte[] data) {
        if (closed || readShut) {
            return;
        }
        if (connected && (source != peerAddress || sourcePort != peerPort)) {
            return;
        }
        if (datagrams.size() < MAX_DATAGRAMS) {
            datagrams.addLast(new Datagram(source, sourcePort, data));
            notifyAll();
        }
    }

    long shutdown(int how) {
        if (how < 0 || how > 2) {
            return -SystemCalls.EINVAL;
        }
        if (datagram) {
            synchronized (this) {
                if (!connected) {
                    return -ENOTCONN;
                }
                if (how != 1) {
                    readShut = true;
                    notifyAll();
                }
                if (how != 0) {
                    writeShut = true;
                }
            }
            return 0;
        }
        Tcp.Connection c = connection;
        if (c == null) {
            return -ENOTCONN;
        }
        if (how != 1) {
            readShut = true;
        }
        if (how != 0) {
            c.close();
        }
        return 0;
    }

    /** {@code [address, port]} for getsockname. */
    synchronized int[] local() {
        if (datagram) {
            return new int[] {boundAddress, boundPort};
        }
        if (connection != null) {
            return new int[] {connection.localAddress(), connection.localPort()};
        }
        return new int[] {boundAddress, listener != null ? listener.port() : boundPort};
    }

    /** {@code [address, port]} for getpeername, or null if not connected. */
    synchronized int[] peer() {
        if (datagram) {
            return connected ? new int[] {peerAddress, peerPort} : null;
        }
        if (connection == null) {
            return null;
        }
        return new int[] {connection.remoteAddress(), connection.remotePort()};
    }
}
