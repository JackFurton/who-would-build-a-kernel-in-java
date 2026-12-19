package duke.kernel.net;

import duke.kernel.time.HpetClock;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * UDP DNS resolver (RFC 1035): resolves hostnames to IPv4 {@code A} records against the DHCP
 * nameserver (or an explicit server for tests), following {@code CNAME} chains and caching answers
 * by TTL. Dotted IPv4 literals and {@code localhost} resolve locally without touching the network.
 */
public final class Dns {

    public static final int PORT = 53;

    private static final int HEADER = 12;
    private static final int TYPE_A = 1;
    private static final int TYPE_CNAME = 5;
    private static final int CLASS_IN = 1;
    private static final int FLAG_QR = 0x8000;
    private static final int FLAG_RD = 0x0100;
    private static final int RCODE_MASK = 0x000F;
    private static final int RCODE_NOERROR = 0;
    private static final int RCODE_NXDOMAIN = 3;

    private static final int MAX_NAME_LENGTH = 253;
    private static final int MAX_LABEL_LENGTH = 63;
    private static final int MAX_JUMPS = 16;
    private static final int MAX_CNAMES = 8;
    private static final int ATTEMPTS = 3;
    private static final long TIMEOUT_NANOS = 1_000_000_000L;
    private static final long MIN_TTL_SECONDS = 1L;
    private static final long MAX_TTL_SECONDS = 3600L;
    private static final int MAX_CACHE_ENTRIES = 64;
    private static final int FIRST_EPHEMERAL = 49152;
    private static final int EPHEMERAL_COUNT = 65536 - FIRST_EPHEMERAL;
    private static final int LOCALHOST = Ipv4.address(127, 0, 0, 1);

    private static final int STATUS_IGNORE = 0;
    private static final int STATUS_ADDRESS = 1;
    private static final int STATUS_CNAME = 2;
    private static final int STATUS_NXDOMAIN = 3;
    private static final int STATUS_NODATA = 4;
    private static final int STATUS_RETRY = 5;

    private static final Object PORT_LOCK = new Object();
    private static int nextPort;
    private static int nextId = 1;

    private record CacheKey(String name, int server, int port) {}

    private record CacheEntry(int address, long expiresAt) {}

    private static final HashMap<CacheKey, CacheEntry> CACHE = new HashMap<>();

    private record DecodedName(String name, int nextOffset) {}

    private record AddressRecord(int address, long ttl) {}

    private record CnameRecord(String target, long ttl) {}

    private record Answer(int status, int address, long ttl, String cname) {}

    private Dns() {
    }

    /**
     * Resolves {@code name} using the DHCP-configured nameserver, or locally if it is an IPv4
     * literal or {@code localhost}. Returns null if {@code name} is invalid, no DNS server is set,
     * or resolution fails.
     */
    public static Integer resolve(String name) {
        if (name == null) {
            return null;
        }
        Integer literal = Ipv4.parse(name);
        if (literal != null) {
            return literal;
        }
        String normalized = normalize(name);
        if (normalized == null) {
            return null;
        }
        if (normalized.equals("localhost")) {
            return LOCALHOST;
        }
        int server = Network.dns();
        if (server == 0) {
            return null;
        }
        return resolveNormalized(normalized, server, PORT, TIMEOUT_NANOS);
    }

    /**
     * Resolves {@code name} against an explicit DNS {@code server} and UDP {@code port}. Uses the
     * default 1-second per-attempt timeout.
     */
    public static Integer resolve(String name, int server, int port) {
        return resolve(name, server, port, TIMEOUT_NANOS);
    }

    /** Resolves {@code name} against {@code server}:{@code port} with a custom per-attempt timeout. */
    public static Integer resolve(String name, int server, int port, long timeoutNanos) {
        if (name == null || server == 0 || port < 1 || port > 65535) {
            return null;
        }
        Integer literal = Ipv4.parse(name);
        if (literal != null) {
            return literal;
        }
        String normalized = normalize(name);
        if (normalized == null) {
            return null;
        }
        if (normalized.equals("localhost")) {
            return LOCALHOST;
        }
        return resolveNormalized(normalized, server, port, timeoutNanos);
    }

    /** True if {@code name} is a syntactically valid DNS hostname (not an IPv4 literal). */
    public static boolean isValidHostname(String name) {
        return name != null && normalize(name) != null;
    }

    /** Clears all cached DNS answers. */
    public static void clearCache() {
        synchronized (CACHE) {
            CACHE.clear();
        }
    }

    /**
     * Synthesizes {@code /etc/resolv.conf} from {@link Network#dns()}, or returns null when no
     * nameserver is configured.
     */
    public static byte[] resolvConf() {
        int server = Network.dns();
        if (server == 0) {
            return null;
        }
        String text = "nameserver " + Ipv4.format(server) + "\n";
        byte[] bytes = new byte[text.length()];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) text.charAt(i);
        }
        return bytes;
    }

    private static Integer resolveNormalized(String original, int server, int port, long timeoutNanos) {
        Integer cached = lookupCache(original, server, port);
        if (cached != null) {
            return cached;
        }
        String current = original;
        Set<String> seen = new HashSet<>();
        seen.add(current);
        long minTtl = MAX_TTL_SECONDS;
        for (int hop = 0; hop <= MAX_CNAMES; hop++) {
            if (hop > 0) {
                Integer hopCached = lookupCache(current, server, port);
                if (hopCached != null) {
                    putCache(original, server, port, hopCached, minTtl);
                    return hopCached;
                }
            }
            Answer answer = query(current, server, port, timeoutNanos);
            if (answer == null) {
                return null;
            }
            if (answer.status == STATUS_ADDRESS) {
                long ttl = Math.min(minTtl, answer.ttl);
                if (ttl > 0) {
                    putCache(current, server, port, answer.address, ttl);
                    if (!current.equals(original)) {
                        putCache(original, server, port, answer.address, ttl);
                    }
                }
                return answer.address;
            }
            if (answer.status == STATUS_CNAME) {
                if (answer.cname == null || !seen.add(answer.cname)) {
                    return null;
                }
                if (answer.ttl < minTtl) {
                    minTtl = answer.ttl;
                }
                current = answer.cname;
                continue;
            }
            return null;
        }
        return null;
    }

    private static Integer lookupCache(String name, int server, int port) {
        long now = HpetClock.nanos();
        synchronized (CACHE) {
            CacheKey key = new CacheKey(name, server, port);
            CacheEntry entry = CACHE.get(key);
            if (entry == null) {
                return null;
            }
            if (now >= entry.expiresAt) {
                CACHE.remove(key);
                return null;
            }
            return entry.address;
        }
    }

    private static void putCache(String name, int server, int port, int address, long ttlSeconds) {
        if (ttlSeconds <= 0) {
            return;
        }
        long clamped = Math.max(MIN_TTL_SECONDS, Math.min(MAX_TTL_SECONDS, ttlSeconds));
        long now = HpetClock.nanos();
        long expiresAt = now + clamped * 1_000_000_000L;
        synchronized (CACHE) {
            if (CACHE.size() >= MAX_CACHE_ENTRIES) {
                CACHE.entrySet().removeIf(e -> now >= e.getValue().expiresAt);
                if (CACHE.size() >= MAX_CACHE_ENTRIES) {
                    CACHE.clear();
                }
            }
            CACHE.put(new CacheKey(name, server, port), new CacheEntry(address, expiresAt));
        }
    }

    /** Per-query receiver state shared between the caller and the UDP receive callback. */
    private static final class Pending {
        final int id;
        final String qname;
        final int server;
        final int serverPort;
        Answer answer;

        Pending(int id, String qname, int server, int serverPort) {
            this.id = id;
            this.qname = qname;
            this.server = server;
            this.serverPort = serverPort;
        }

        void receive(int source, int sourcePort, byte[] data) {
            if (source != server || sourcePort != serverPort) {
                return;
            }
            Answer parsed = parseResponse(data, id, qname);
            if (parsed.status == STATUS_IGNORE) {
                return;
            }
            synchronized (this) {
                if (answer == null) {
                    answer = parsed;
                }
            }
        }
    }

    private static Answer query(String qname, int server, int port, long timeoutNanos) {
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            int id = allocateId();
            byte[] packet = buildQuery(qname, id);
            if (packet == null) {
                return null;
            }
            Pending pending = new Pending(id, qname, server, port);
            int localPort = bindEphemeral(pending::receive);
            if (localPort < 0) {
                return null;
            }
            try {
                if (!Udp.send(server, localPort, port, packet)) {
                    return null;
                }
                long deadline = HpetClock.nanos() + timeoutNanos;
                while (HpetClock.nanos() < deadline) {
                    if (!Network.poll()) {
                        Thread.yield();
                    }
                    Answer got;
                    synchronized (pending) {
                        got = pending.answer;
                    }
                    if (got != null) {
                        if (got.status == STATUS_RETRY) {
                            break;
                        }
                        return got;
                    }
                }
            } finally {
                Udp.unbind(localPort);
            }
        }
        return null;
    }

    private static int allocateId() {
        synchronized (PORT_LOCK) {
            int id = ((int) HpetClock.nanos() ^ (nextId++ * 0x9E37)) & 0xFFFF;
            return id == 0 ? 1 : id;
        }
    }

    private static int bindEphemeral(Udp.Receiver receiver) {
        for (int i = 0; i < EPHEMERAL_COUNT; i++) {
            int port;
            synchronized (PORT_LOCK) {
                port = FIRST_EPHEMERAL + nextPort;
                nextPort = (nextPort + 1) % EPHEMERAL_COUNT;
            }
            if (Udp.bind(port, receiver)) {
                return port;
            }
        }
        return -1;
    }

    /** Encodes a single-question RFC 1035 {@code IN A} query for {@code qname}. */
    static byte[] buildQuery(String qname, int id) {
        int qnameLength = qname.length() + 2;
        byte[] packet = new byte[HEADER + qnameLength + 4];
        Wire.put16(packet, 0, id);
        Wire.put16(packet, 2, FLAG_RD);
        Wire.put16(packet, 4, 1); // QDCOUNT = 1
        int at = HEADER;
        int start = 0;
        while (start < qname.length()) {
            int dot = qname.indexOf('.', start);
            int end = dot < 0 ? qname.length() : dot;
            int len = end - start;
            if (len == 0 || len > MAX_LABEL_LENGTH) {
                return null;
            }
            packet[at++] = (byte) len;
            for (int i = start; i < end; i++) {
                packet[at++] = (byte) qname.charAt(i);
            }
            start = end + 1;
        }
        packet[at++] = 0;
        Wire.put16(packet, at, TYPE_A);
        Wire.put16(packet, at + 2, CLASS_IN);
        return packet;
    }

    private static Answer parseResponse(byte[] data, int expectedId, String qname) {
        if (data.length < HEADER) {
            return new Answer(STATUS_IGNORE, 0, 0, null);
        }
        int id = Wire.get16(data, 0);
        int flags = Wire.get16(data, 2);
        if (id != expectedId || (flags & FLAG_QR) == 0) {
            return new Answer(STATUS_IGNORE, 0, 0, null);
        }
        int qdCount = Wire.get16(data, 4);
        int anCount = Wire.get16(data, 6);
        int at = HEADER;
        boolean matchedQuestion = false;
        for (int i = 0; i < qdCount; i++) {
            DecodedName decoded = decodeName(data, at);
            if (decoded == null || decoded.nextOffset + 4 > data.length) {
                return new Answer(STATUS_IGNORE, 0, 0, null);
            }
            int qtype = Wire.get16(data, decoded.nextOffset);
            int qclass = Wire.get16(data, decoded.nextOffset + 2);
            if (i == 0 && decoded.name.equals(qname) && qtype == TYPE_A && qclass == CLASS_IN) {
                matchedQuestion = true;
            }
            at = decoded.nextOffset + 4;
        }
        if (qdCount > 0 && !matchedQuestion) {
            return new Answer(STATUS_IGNORE, 0, 0, null);
        }
        int rcode = flags & RCODE_MASK;
        if (rcode == RCODE_NXDOMAIN) {
            return new Answer(STATUS_NXDOMAIN, 0, 0, null);
        }
        if (rcode != RCODE_NOERROR) {
            return new Answer(STATUS_RETRY, 0, 0, null);
        }

        Map<String, AddressRecord> aRecords = new HashMap<>();
        Map<String, CnameRecord> cnames = new HashMap<>();
        for (int i = 0; i < anCount; i++) {
            DecodedName owner = decodeName(data, at);
            if (owner == null || owner.nextOffset + 10 > data.length) {
                break;
            }
            int rr = owner.nextOffset;
            int type = Wire.get16(data, rr);
            int clazz = Wire.get16(data, rr + 2);
            int rawTtl = Wire.get32(data, rr + 4);
            long ttl = rawTtl > 0 ? rawTtl : 0L;
            int rdLength = Wire.get16(data, rr + 8);
            int rdata = rr + 10;
            if (rdata + rdLength > data.length) {
                break;
            }
            if (clazz == CLASS_IN) {
                if (type == TYPE_A && rdLength == 4) {
                    aRecords.putIfAbsent(owner.name, new AddressRecord(Wire.get32(data, rdata), ttl));
                } else if (type == TYPE_CNAME) {
                    DecodedName target = decodeName(data, rdata);
                    if (target != null && !target.name.isEmpty()) {
                        cnames.putIfAbsent(owner.name, new CnameRecord(target.name, ttl));
                    }
                }
            }
            at = rdata + rdLength;
        }

        String cur = qname;
        Set<String> visited = new HashSet<>();
        visited.add(cur);
        long minTtl = MAX_TTL_SECONDS;
        for (int hop = 0; hop <= MAX_CNAMES; hop++) {
            AddressRecord rec = aRecords.get(cur);
            if (rec != null) {
                return new Answer(STATUS_ADDRESS, rec.address, Math.min(minTtl, rec.ttl), null);
            }
            CnameRecord cn = cnames.get(cur);
            if (cn != null) {
                if (!visited.add(cn.target)) {
                    return new Answer(STATUS_NODATA, 0, 0, null);
                }
                if (cn.ttl < minTtl) {
                    minTtl = cn.ttl;
                }
                cur = cn.target;
                continue;
            }
            if (hop > 0) {
                return new Answer(STATUS_CNAME, 0, minTtl, cur);
            }
            return new Answer(STATUS_NODATA, 0, 0, null);
        }
        return new Answer(STATUS_NODATA, 0, 0, null);
    }

    /** Decodes an RFC 1035 domain name starting at {@code offset}, following compression pointers safely. */
    private static DecodedName decodeName(byte[] data, int offset) {
        StringBuilder sb = new StringBuilder();
        int pos = offset;
        int after = -1;
        int jumps = 0;
        while (true) {
            if (pos < 0 || pos >= data.length) {
                return null;
            }
            int len = data[pos] & 0xFF;
            if (len == 0) {
                if (after < 0) {
                    after = pos + 1;
                }
                return new DecodedName(sb.toString(), after);
            }
            if ((len & 0xC0) == 0xC0) {
                if (pos + 1 >= data.length || ++jumps > MAX_JUMPS) {
                    return null;
                }
                int target = (len & 0x3F) << 8 | data[pos + 1] & 0xFF;
                if (target >= data.length) {
                    return null;
                }
                if (after < 0) {
                    after = pos + 2;
                }
                pos = target;
            } else if ((len & 0xC0) != 0) {
                return null;
            } else {
                if (pos + 1 + len > data.length) {
                    return null;
                }
                if (sb.length() > 0) {
                    sb.append('.');
                }
                if (sb.length() + len > MAX_NAME_LENGTH) {
                    return null;
                }
                for (int i = 0; i < len; i++) {
                    int c = data[pos + 1 + i] & 0xFF;
                    if (c >= 'A' && c <= 'Z') {
                        c += 32;
                    }
                    sb.append((char) c);
                }
                pos += 1 + len;
            }
        }
    }

    /**
     * Lowercases {@code name}, strips an optional trailing dot, and checks RFC 1035/1123 hostname
     * rules (including rejecting an all-numeric final label so partial IPs like {@code 10.0.2}
     * are not mistaken for hostnames). Returns null if invalid.
     */
    static String normalize(String name) {
        int end = name.length();
        if (end > 0 && name.charAt(end - 1) == '.') {
            end--;
        }
        if (end == 0 || end > MAX_NAME_LENGTH) {
            return null;
        }
        StringBuilder out = new StringBuilder(end);
        int labelLen = 0;
        boolean lastLabelAllDigits = true;
        char prev = 0;
        for (int i = 0; i < end; i++) {
            char c = name.charAt(i);
            if (c == '.') {
                if (labelLen == 0 || prev == '-') {
                    return null;
                }
                out.append('.');
                labelLen = 0;
                lastLabelAllDigits = true;
                prev = '.';
                continue;
            }
            if (c >= 'A' && c <= 'Z') {
                c = (char) (c + 32);
            }
            boolean digit = c >= '0' && c <= '9';
            boolean letter = c >= 'a' && c <= 'z';
            if (!digit && !letter && c != '-') {
                return null;
            }
            if (labelLen == 0 && c == '-') {
                return null;
            }
            if (++labelLen > MAX_LABEL_LENGTH) {
                return null;
            }
            if (!digit) {
                lastLabelAllDigits = false;
            }
            out.append(c);
            prev = c;
        }
        if (labelLen == 0 || prev == '-' || lastLabelAllDigits) {
            return null;
        }
        return out.toString();
    }
}
