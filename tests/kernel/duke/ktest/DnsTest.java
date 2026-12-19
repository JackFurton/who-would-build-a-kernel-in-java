package duke.ktest;

import static duke.ktest.Assert.assertEquals;
import static duke.ktest.Assert.assertTrue;

import duke.kernel.net.Dns;
import duke.kernel.net.Ipv4;
import duke.kernel.net.Udp;

/** Tests the RFC 1035 UDP DNS resolver deterministically against loopback mock servers. */
final class DnsTest {

    private static final int LOOPBACK = Ipv4.address(127, 0, 0, 1);
    private static final long SHORT_TIMEOUT = 100_000_000L; // 100 ms

    static void testLocalhostLiteralsAndValidation() {
        assertEquals(Ipv4.address(10, 0, 3, 2), (int) Dns.resolve("10.0.3.2"), "ipv4 literal");
        assertEquals(LOOPBACK, (int) Dns.resolve("localhost"), "localhost");
        assertEquals(LOOPBACK, (int) Dns.resolve("LOCALHOST."), "uppercase localhost with trailing dot");

        assertTrue(Dns.isValidHostname("example.com"), "example.com");
        assertTrue(Dns.isValidHostname("sub-1.Example.ORG."), "sub-1.Example.ORG.");
        assertTrue(Dns.isValidHostname("localhost"), "localhost");

        assertTrue(!Dns.isValidHostname(""), "empty");
        assertTrue(!Dns.isValidHostname("."), "root dot");
        assertTrue(!Dns.isValidHostname("a..b"), "empty label");
        assertTrue(!Dns.isValidHostname("-bad.com"), "leading hyphen");
        assertTrue(!Dns.isValidHostname("bad-.com"), "trailing hyphen");
        assertTrue(!Dns.isValidHostname("10.0.2"), "all-numeric final label");
        assertTrue(!Dns.isValidHostname("bad_char.com"), "underscore");
        assertTrue(!Dns.isValidHostname("a".repeat(64) + ".com"), "label over 63 chars");
        assertTrue(Dns.resolve("10.0.2") == null, "invalid host returns null");
    }

    static void testResolvesARecordWithCompressionAndCache() {
        Dns.clearCache();
        int port = 5353;
        int[] queries = {0};
        int expectedIp = Ipv4.address(93, 184, 216, 34);
        assertTrue(Udp.bind(port, (source, sourcePort, req) -> {
            queries[0]++;
            int id = u16(req, 0);
            String qname = decodeSimpleQname(req);
            if (!qname.equals("example.com")) {
                return;
            }
            // Answer section: one AAAA record (skipped) + one compressed A record pointing to qname (0xC00C).
            byte[] resp = response(id, req, 0, 2, new byte[][] {
                    rrCompressed(0xC00C, 28, 1, 60, new byte[16]),
                    rrCompressed(0xC00C, 1, 1, 60, ipBytes(expectedIp))
            });
            Udp.send(source, port, sourcePort, resp);
        }), "bind mock dns");
        try {
            Integer first = Dns.resolve("example.com", LOOPBACK, port, SHORT_TIMEOUT);
            assertTrue(first != null, "resolved example.com");
            assertEquals(expectedIp, (int) first, "A record value");
            assertEquals(1, queries[0], "one query sent");

            // Case-insensitive + trailing dot should hit the TTL cache without hitting the server.
            Integer cached = Dns.resolve("Example.COM.", LOOPBACK, port, SHORT_TIMEOUT);
            assertTrue(cached != null, "cached hit");
            assertEquals(expectedIp, (int) cached, "cached value");
            assertEquals(1, queries[0], "cache prevented second query");

            Dns.clearCache();
            Integer afterClear = Dns.resolve("example.com", LOOPBACK, port, SHORT_TIMEOUT);
            assertTrue(afterClear != null, "resolved after clearCache");
            assertEquals(expectedIp, (int) afterClear, "value after clear");
            assertEquals(2, queries[0], "re-queried after clearCache");
        } finally {
            Udp.unbind(port);
            Dns.clearCache();
        }
    }

    static void testFollowsCnameChainsInPacketAndAcrossQueries() {
        Dns.clearCache();
        int port = 5354;
        int[] queries = {0};
        int inPacketIp = Ipv4.address(198, 51, 100, 7);
        int multiHopIp = Ipv4.address(203, 0, 113, 9);
        assertTrue(Udp.bind(port, (source, sourcePort, req) -> {
            queries[0]++;
            int id = u16(req, 0);
            String qname = decodeSimpleQname(req);
            byte[] resp = switch (qname) {
                case "www.example.com" -> response(id, req, 0, 2, new byte[][] {
                        rrCompressed(0xC00C, 5, 1, 60, encodeName("app.example.com")),
                        rrNamed("app.example.com", 1, 1, 60, ipBytes(inPacketIp))
                });
                case "alias.example.com" -> response(id, req, 0, 1, new byte[][] {
                        rrCompressed(0xC00C, 5, 1, 60, encodeName("target.example.com"))
                });
                case "target.example.com" -> response(id, req, 0, 1, new byte[][] {
                        rrCompressed(0xC00C, 1, 1, 60, ipBytes(multiHopIp))
                });
                case "loop1.example.com" -> response(id, req, 0, 1, new byte[][] {
                        rrCompressed(0xC00C, 5, 1, 60, encodeName("loop2.example.com"))
                });
                case "loop2.example.com" -> response(id, req, 0, 1, new byte[][] {
                        rrCompressed(0xC00C, 5, 1, 60, encodeName("loop1.example.com"))
                });
                default -> response(id, req, 3, 0, new byte[0][]);
            };
            Udp.send(source, port, sourcePort, resp);
        }), "bind mock cname dns");
        try {
            // In-packet CNAME + A resolves in a single round trip.
            Integer a = Dns.resolve("www.example.com", LOOPBACK, port, SHORT_TIMEOUT);
            assertTrue(a != null, "in-packet cname resolved");
            assertEquals(inPacketIp, (int) a, "in-packet cname ip");
            assertEquals(1, queries[0], "single query for in-packet cname");

            // Multi-query CNAME follows to target.example.com.
            Integer b = Dns.resolve("alias.example.com", LOOPBACK, port, SHORT_TIMEOUT);
            assertTrue(b != null, "multi-hop cname resolved");
            assertEquals(multiHopIp, (int) b, "multi-hop cname ip");
            assertEquals(3, queries[0], "two additional queries for multi-hop cname");

            // CNAME loop terminates cleanly with null.
            Integer loop = Dns.resolve("loop1.example.com", LOOPBACK, port, SHORT_TIMEOUT);
            assertTrue(loop == null, "cname loop returns null");
        } finally {
            Udp.unbind(port);
            Dns.clearCache();
        }
    }

    static void testNxdomainFastFailAndRetryOnDropOrServfail() {
        Dns.clearCache();
        int port = 5355;
        int[] nxQueries = {0};
        int[] flakyQueries = {0};
        int flakyIp = Ipv4.address(192, 0, 2, 42);
        assertTrue(Udp.bind(port, (source, sourcePort, req) -> {
            int id = u16(req, 0);
            String qname = decodeSimpleQname(req);
            if (qname.equals("missing.example.com")) {
                nxQueries[0]++;
                Udp.send(source, port, sourcePort, response(id, req, 3, 0, new byte[0][]));
            } else if (qname.equals("flaky.example.com")) {
                flakyQueries[0]++;
                if (flakyQueries[0] == 1) {
                    // Drop the first attempt to exercise timeout retry.
                    return;
                }
                if (flakyQueries[0] == 2) {
                    // Return SERVFAIL on the second attempt.
                    Udp.send(source, port, sourcePort, response(id, req, 2, 0, new byte[0][]));
                    return;
                }
                Udp.send(source, port, sourcePort, response(id, req, 0, 1, new byte[][] {
                        rrCompressed(0xC00C, 1, 1, 30, ipBytes(flakyIp))
                }));
            }
        }), "bind mock retry dns");
        try {
            assertTrue(Dns.resolve("missing.example.com", LOOPBACK, port, SHORT_TIMEOUT) == null, "nxdomain returns null");
            assertEquals(1, nxQueries[0], "nxdomain does not retry");

            Integer ok = Dns.resolve("flaky.example.com", LOOPBACK, port, SHORT_TIMEOUT);
            assertTrue(ok != null, "flaky host resolved on third attempt");
            assertEquals(flakyIp, (int) ok, "flaky host ip");
            assertEquals(3, flakyQueries[0], "retried after drop and servfail");
        } finally {
            Udp.unbind(port);
            Dns.clearCache();
        }
    }

    static void testIgnoresSpoofedIdAndHandlesPointerLoopSafely() {
        Dns.clearCache();
        int port = 5356;
        int goodIp = Ipv4.address(192, 0, 2, 99);
        assertTrue(Udp.bind(port, (source, sourcePort, req) -> {
            int id = u16(req, 0);
            // 1. Wrong transaction ID (must be ignored).
            Udp.send(source, port, sourcePort, response(id ^ 1, req, 0, 1, new byte[][] {
                    rrCompressed(0xC00C, 1, 1, 60, ipBytes(Ipv4.address(1, 2, 3, 4)))
            }));
            // 2. Truncated packet (must be ignored).
            Udp.send(source, port, sourcePort, new byte[] {0, 1, 2});
            // 3. Valid response arrives right after.
            Udp.send(source, port, sourcePort, response(id, req, 0, 1, new byte[][] {
                    rrCompressed(0xC00C, 1, 1, 60, ipBytes(goodIp))
            }));
        }), "bind mock spoof dns");
        try {
            Integer resolved = Dns.resolve("spoof.example.com", LOOPBACK, port, SHORT_TIMEOUT);
            assertTrue(resolved != null, "resolved despite spoofed packets");
            assertEquals(goodIp, (int) resolved, "accepted valid reply");
        } finally {
            Udp.unbind(port);
            Dns.clearCache();
        }

        // Pointer loop in answer section must not hang or throw.
        int loopPort = 5357;
        assertTrue(Udp.bind(loopPort, (source, sourcePort, req) -> {
            int id = u16(req, 0);
            int answerStart = req.length;
            byte[] badRr = new byte[] {(byte) (0xC0 | answerStart >>> 8), (byte) answerStart,
                    0, 1, 0, 1, 0, 0, 0, 60, 0, 4, 1, 2, 3, 4};
            Udp.send(source, loopPort, sourcePort, response(id, req, 0, 1, new byte[][] {badRr}));
        }), "bind mock ptrloop dns");
        try {
            assertTrue(Dns.resolve("ptrloop.example.com", LOOPBACK, loopPort, SHORT_TIMEOUT) == null,
                    "pointer loop returns null cleanly");
        } finally {
            Udp.unbind(loopPort);
            Dns.clearCache();
        }
    }

    // ── Minimal DNS wire helpers for the mock servers ─────────────────────────

    private static int u16(byte[] b, int at) {
        return (b[at] & 0xFF) << 8 | b[at + 1] & 0xFF;
    }

    private static void put16(byte[] b, int at, int v) {
        b[at] = (byte) (v >>> 8);
        b[at + 1] = (byte) v;
    }

    private static void put32(byte[] b, int at, int v) {
        put16(b, at, v >>> 16);
        put16(b, at + 2, v);
    }

    private static byte[] ipBytes(int ip) {
        return new byte[] {(byte) (ip >>> 24), (byte) (ip >>> 16), (byte) (ip >>> 8), (byte) ip};
    }

    private static String decodeSimpleQname(byte[] req) {
        StringBuilder sb = new StringBuilder();
        int at = 12;
        while (at < req.length) {
            int len = req[at++] & 0xFF;
            if (len == 0) {
                break;
            }
            if (sb.length() > 0) {
                sb.append('.');
            }
            for (int i = 0; i < len && at < req.length; i++) {
                sb.append((char) (req[at++] & 0xFF));
            }
        }
        return sb.toString();
    }

    private static byte[] encodeName(String name) {
        byte[] out = new byte[name.length() + 2];
        int at = 0;
        int start = 0;
        while (start < name.length()) {
            int dot = name.indexOf('.', start);
            int end = dot < 0 ? name.length() : dot;
            out[at++] = (byte) (end - start);
            for (int i = start; i < end; i++) {
                out[at++] = (byte) name.charAt(i);
            }
            start = end + 1;
        }
        out[at] = 0;
        return out;
    }

    private static byte[] rrCompressed(int pointer, int type, int clazz, int ttl, byte[] rdata) {
        byte[] out = new byte[12 + rdata.length];
        put16(out, 0, pointer);
        put16(out, 2, type);
        put16(out, 4, clazz);
        put32(out, 6, ttl);
        put16(out, 10, rdata.length);
        System.arraycopy(rdata, 0, out, 12, rdata.length);
        return out;
    }

    private static byte[] rrNamed(String owner, int type, int clazz, int ttl, byte[] rdata) {
        byte[] name = encodeName(owner);
        byte[] out = new byte[name.length + 10 + rdata.length];
        System.arraycopy(name, 0, out, 0, name.length);
        int at = name.length;
        put16(out, at, type);
        put16(out, at + 2, clazz);
        put32(out, at + 4, ttl);
        put16(out, at + 8, rdata.length);
        System.arraycopy(rdata, 0, out, at + 10, rdata.length);
        return out;
    }

    private static byte[] response(int id, byte[] req, int rcode, int anCount, byte[][] answers) {
        int extra = 0;
        for (byte[] a : answers) {
            extra += a.length;
        }
        byte[] out = new byte[req.length + extra];
        System.arraycopy(req, 0, out, 0, req.length);
        put16(out, 0, id);
        put16(out, 2, 0x8180 | (rcode & 0xF)); // QR=1, RD=1, RA=1
        put16(out, 4, 1);
        put16(out, 6, anCount);
        put16(out, 8, 0);
        put16(out, 10, 0);
        int at = req.length;
        for (byte[] a : answers) {
            System.arraycopy(a, 0, out, at, a.length);
            at += a.length;
        }
        return out;
    }
}
