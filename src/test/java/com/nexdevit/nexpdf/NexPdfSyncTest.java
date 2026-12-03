package com.nexdevit.nexpdf;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;

/**
 * {@link NexPdfSync} against a scripted SSE server, a scripted WebSocket server and a stub engine (no
 * native library; the merge rules are tested in Rust, the real engine in {@link NexPdfSyncE2ETest}).
 */
class NexPdfSyncTest {
    private static void until(BooleanSupplier cond, String what) throws InterruptedException {
        for (int i = 0; i < 500; i++) {
            if (cond.getAsBoolean()) return;
            Thread.sleep(10);
        }
        fail("timed out waiting for " + what);
    }

    static final class StubEngine implements NexPdfSync.Engine {
        volatile String clientId;
        final List<Map<String, Object>> applied = new CopyOnWriteArrayList<>();
        final List<Object> pending = new ArrayList<>();
        volatile boolean failApply;
        long clock;

        @Override public void setClientId(String id) { clientId = id; }

        @Override public synchronized String exportLocalJson(long since) {
            List<Object> out = new ArrayList<>();
            for (Object o : pending) {
                if (SyncJson.num(SyncJson.obj(SyncJson.obj(o).get("version")).get("lamport"), 0) > since) out.add(o);
            }
            Map<String, Object> set = new LinkedHashMap<>();
            set.put("format", "nexpdf-sync/2");
            set.put("client", clientId);
            set.put("clock", clock);
            set.put("changes", out);
            return SyncJson.write(set);
        }

        @Override public String applyJson(String json) {
            if (failApply) throw new NexPdfException("apply failed");
            Map<String, Object> set = SyncJson.parseObject(json);
            applied.add(set);
            List<Object> ids = new ArrayList<>();
            List<Object> conflicts = new ArrayList<>();
            for (Object o : SyncJson.arr(set.get("changes"))) {
                Map<String, Object> c = SyncJson.obj(o);
                ids.add(c.get("id"));
                if (Boolean.TRUE.equals(SyncJson.obj(c.get("data")).get("conflict"))) conflicts.add(Collections.singletonMap("id", c.get("id")));
            }
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("ok", true);
            r.put("applied", ids);
            r.put("conflicts", conflicts);
            return SyncJson.write(r);
        }

        synchronized void edit(String id) {
            clock++;
            pending.add(change(id, clientId, clock, false));
        }
    }

    static Map<String, Object> change(String id, String client, long lamport, boolean conflict) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("lamport", lamport);
        v.put("client", client);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("page", 0L);
        if (conflict) data.put("conflict", true);
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("id", id);
        c.put("type", "annotation");
        c.put("version", v);
        c.put("deleted", false);
        c.put("data", data);
        return c;
    }

    /** Scripted HTTP server (no WebSocket endpoint): each stream takes its events from a queue; "END" closes it. */
    static final class FakeServer implements AutoCloseable {
        final HttpServer http;
        final ExecutorService pool = Executors.newCachedThreadPool();
        final List<BlockingQueue<String>> streams = new CopyOnWriteArrayList<>();
        final List<String> streamQueries = new CopyOnWriteArrayList<>();
        final List<String> authHeaders = new CopyOnWriteArrayList<>();
        final List<String> wsAttempts = new CopyOnWriteArrayList<>();
        final List<Map<String, Object>> pushes = new CopyOnWriteArrayList<>();
        final List<Map<String, Object>> presence = new CopyOnWriteArrayList<>();
        volatile int streamStatus = 200;
        volatile boolean failPush;

        FakeServer() throws IOException {
            http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            http.createContext("/s/abc/api/sync/stream", this::stream);
            http.createContext("/s/abc/api/sync/ws", ex -> {
                wsAttempts.add(ex.getRequestURI().getRawQuery());
                reply(ex, 404, "no upgrades here");
            });
            http.createContext("/s/abc/api/sync/push", ex -> {
                Map<String, Object> set = SyncJson.parseObject(body(ex));
                pushes.add(set);
                List<Object> ids = new ArrayList<>();
                for (Object o : SyncJson.arr(set.get("changes"))) ids.add(SyncJson.obj(o).get("id"));
                Map<String, Object> r = new LinkedHashMap<>();
                r.put("ok", !failPush);
                r.put("seq", 10L + pushes.size());
                r.put("applied", ids);
                r.put("conflicts", new ArrayList<>());
                if (failPush) r.put("error", "boom");
                reply(ex, failPush ? 500 : 200, SyncJson.write(r));
            });
            http.createContext("/s/abc/api/sync/presence", ex -> {
                presence.add(SyncJson.parseObject(body(ex)));
                reply(ex, 200, "{\"ok\":true}");
            });
            http.createContext("/s/abc/api/sync/document", ex -> {
                ex.getResponseHeaders().add("X-Sync-Seq", "42");
                byte[] pdf = "%PDF-1.7 fake".getBytes(StandardCharsets.US_ASCII);
                ex.sendResponseHeaders(200, pdf.length);
                try (OutputStream o = ex.getResponseBody()) {
                    o.write(pdf);
                }
            });
            http.setExecutor(pool); // streams block their thread
            http.start();
        }

        String url() {
            return "http://127.0.0.1:" + http.getAddress().getPort() + "/s/abc/";
        }

        void send(int stream, String event, String json) throws InterruptedException {
            until(() -> streams.size() > stream, "stream " + stream);
            streams.get(stream).add("event: " + event + "\r\ndata: " + json + "\r\n\r\n");
        }

        private void stream(HttpExchange ex) throws IOException {
            streamQueries.add(ex.getRequestURI().getRawQuery());
            authHeaders.add(String.valueOf(ex.getRequestHeaders().getFirst("Authorization")));
            if (streamStatus != 200) {
                reply(ex, streamStatus, "no");
                return;
            }
            BlockingQueue<String> q = new LinkedBlockingQueue<>();
            ex.getResponseHeaders().add("Content-Type", "text/event-stream");
            ex.sendResponseHeaders(200, 0);
            streams.add(q);
            try (OutputStream o = ex.getResponseBody()) {
                o.write(": hi\n\n".getBytes(StandardCharsets.UTF_8));
                o.flush();
                for (;;) {
                    String m = q.poll(5, TimeUnit.SECONDS);
                    if (m == null) m = ": ping\n\n";
                    if (m.equals("END")) return;
                    o.write(m.getBytes(StandardCharsets.UTF_8));
                    o.flush();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (IOException ignored) {
                // client went away
            }
        }

        private static String body(HttpExchange ex) throws IOException {
            return new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        }

        private static void reply(HttpExchange ex, int code, String s) throws IOException {
            byte[] b = s.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(code, b.length);
            try (OutputStream o = ex.getResponseBody()) {
                o.write(b);
            }
        }

        @Override public void close() {
            http.stop(0);
            pool.shutdownNow();
        }
    }

    /** A minimal RFC 6455 server for one connection at a time: records the handshake and the client's messages. */
    static final class FakeSocketServer implements AutoCloseable {
        final ServerSocket server = new ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress());
        final List<Map<String, String>> handshakes = new CopyOnWriteArrayList<>();
        final BlockingQueue<String> received = new LinkedBlockingQueue<>();
        volatile Socket current;
        volatile int refuseStatus;

        FakeSocketServer() throws IOException {
            Thread t = new Thread(() -> {
                try {
                    for (;;) serve(server.accept());
                } catch (IOException ignored) {
                    // closed
                }
            }, "fake-ws");
            t.setDaemon(true);
            t.start();
        }

        String url() {
            return "http://127.0.0.1:" + server.getLocalPort() + "/s/abc";
        }

        private void serve(Socket s) throws IOException {
            InputStream in = s.getInputStream();
            Map<String, String> h = new LinkedHashMap<>();
            String first = readLine(in);
            h.put(":path", first.split(" ")[1]);
            for (String l; !(l = readLine(in)).isEmpty(); ) {
                int c = l.indexOf(':');
                h.put(l.substring(0, c).trim().toLowerCase(), l.substring(c + 1).trim());
            }
            handshakes.add(h);
            OutputStream out = s.getOutputStream();
            if (refuseStatus != 0) {
                out.write(("HTTP/1.1 " + refuseStatus + " No\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                s.close();
                return;
            }
            String accept;
            try {
                accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1")
                    .digest((h.get("sec-websocket-key") + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.US_ASCII)));
            } catch (java.security.NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
            out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: " + accept
                + "\r\nSec-WebSocket-Protocol: nexpdf-sync\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();
            current = s;
            Thread reader = new Thread(() -> {
                try {
                    for (;;) {
                        int b0 = in.read();
                        if (b0 < 0) return;
                        int b1 = in.read();
                        long len = b1 & 0x7f;
                        if (len == 126) len = (in.read() << 8) | in.read();
                        else if (len == 127) {
                            len = 0;
                            for (int i = 0; i < 8; i++) len = (len << 8) | in.read();
                        }
                        byte[] mask = in.readNBytes(4);
                        byte[] p = in.readNBytes((int) len);
                        for (int i = 0; i < p.length; i++) p[i] ^= mask[i % 4];
                        int op = b0 & 0x0f;
                        if (op == 1) received.add(new String(p, StandardCharsets.UTF_8));
                        if (op == 8) return;
                    }
                } catch (IOException ignored) {
                    // closed
                }
            }, "fake-ws-reader");
            reader.setDaemon(true);
            reader.start();
        }

        void sendEvent(String event, String dataJson) throws IOException {
            byte[] p = ("{\"event\":\"" + event + "\",\"data\":" + dataJson + "}").getBytes(StandardCharsets.UTF_8);
            ByteArrayOutputStream f = new ByteArrayOutputStream();
            f.write(0x81);
            if (p.length < 126) {
                f.write(p.length);
            } else {
                f.write(126);
                f.write(p.length >> 8);
                f.write(p.length & 0xff);
            }
            f.write(p);
            synchronized (this) {
                OutputStream o = current.getOutputStream();
                o.write(f.toByteArray());
                o.flush();
            }
        }

        void drop() throws IOException {
            current.close();
        }

        private static String readLine(InputStream in) throws IOException {
            StringBuilder b = new StringBuilder();
            for (int c; (c = in.read()) >= 0 && c != '\n'; ) if (c != '\r') b.append((char) c);
            return b.toString();
        }

        @Override public void close() throws IOException {
            server.close();
            Socket s = current;
            if (s != null) s.close();
        }
    }

    @Test
    void json() {
        Object v = SyncJson.parse(" {\"a\":[1,-2.5,true,null,\"x\\\"\\u00e9\\n\"],\"b\":{}} ");
        assertEquals("{\"a\":[1,-2.5,true,null,\"x\\\"é\\n\"],\"b\":{}}", SyncJson.write(v));
        assertEquals(18446744073709L, SyncJson.num(SyncJson.parseObject("{\"n\":18446744073709}").get("n"), 0));
        assertThrows(IllegalArgumentException.class, () -> SyncJson.parse("{\"a\":1,}"));
    }

    @Test
    void sseParser() {
        List<String> got = new ArrayList<>();
        NexPdfSync.SseParser p = new NexPdfSync.SseParser((e, d) -> got.add(e + "|" + d));
        for (String l : new String[] {"event: changes", "data: {\"a\":1}", "", ": ping", "", "data: l1", "data:l2", "", "event:x"}) p.line(l);
        assertEquals(List.of("changes|{\"a\":1}", "message|l1\nl2"), got);
    }

    @Test
    void streamPresenceEchoesAndFallback() throws Exception {
        try (FakeServer server = new FakeServer()) {
            StubEngine engine = new StubEngine();
            NexPdfSync.Options o = new NexPdfSync.Options(server.url());
            o.clientId = "me";
            o.name = "Me Too";
            o.token = "nxt_1";
            o.flushIntervalMs = 0;
            List<String> remote = new CopyOnWriteArrayList<>();
            List<String> conflicts = new CopyOnWriteArrayList<>();
            List<List<NexPdfSync.Peer>> peers = new CopyOnWriteArrayList<>();
            NexPdfSync sync = new NexPdfSync(engine, o, new NexPdfSync.Listener() {
                @Override public void onRemote(String report, int n) { remote.add(report); }
                @Override public void onConflict(String c) { conflicts.add(c); }
                @Override public void onPresence(List<NexPdfSync.Peer> p) { peers.add(p); }
            });
            try {
                assertEquals("me", engine.clientId, "client id set on the engine");
                java.util.concurrent.CompletableFuture<Void> ready = sync.connect();
                server.send(0, "hello", "{\"seq\":3,\"clock\":2,\"client\":\"me\"}");
                ready.get(5, TimeUnit.SECONDS);
                assertEquals(NexPdfSync.Status.ONLINE, sync.status());
                assertEquals(NexPdfSync.Transport.SSE, sync.transport(), "AUTO falls back to SSE without a socket endpoint");
                assertEquals(1, server.wsAttempts.size(), "the socket was tried first");
                assertEquals("since=0&client=me&name=Me+Too", server.streamQueries.get(0));
                assertEquals("Bearer nxt_1", server.authHeaders.get(0));

                Map<String, Object> batch = new LinkedHashMap<>();
                batch.put("client", "bob");
                batch.put("seq", 5L);
                batch.put("changes", List.of(change("a1", "bob", 4, false), change("a2", "me", 3, false)));
                server.send(0, "changes", SyncJson.write(batch));
                until(() -> remote.size() == 1, "remote");
                List<Object> ids = new ArrayList<>();
                for (Object c : SyncJson.arr(engine.applied.get(0).get("changes"))) ids.add(SyncJson.obj(c).get("id"));
                assertEquals(List.of("a1"), ids, "own changes are skipped");
                until(() -> sync.seq() == 5, "seq 5");

                server.send(0, "changes", "{\"client\":\"me\",\"seq\":6,\"changes\":[" + SyncJson.write(change("a3", "me", 5, false)) + "]}");
                until(() -> sync.seq() == 6, "seq 6");
                assertEquals(1, engine.applied.size(), "an echo applies nothing");

                server.send(0, "changes", "{\"client\":\"carol\",\"seq\":7,\"changes\":[" + SyncJson.write(change("a4", "carol", 9, true)) + "]}");
                until(() -> conflicts.size() == 1, "conflict");

                // A batch the engine cannot apply does not advance seq (it comes again after a reconnect).
                engine.failApply = true;
                server.send(0, "changes", "{\"client\":\"dan\",\"seq\":8,\"changes\":[" + SyncJson.write(change("a5", "dan", 10, false)) + "]}");
                server.send(0, "presence", "{\"peers\":[{\"client\":\"me\"},{\"client\":\"bob\",\"name\":\"Bob\",\"page\":2,\"cursor\":{\"x\":1.5,\"y\":2}}]}");
                until(() -> peers.size() == 1, "presence");
                assertEquals(7, sync.seq(), "failed apply keeps seq");
                engine.failApply = false;

                assertEquals(1, sync.peers().size());
                assertEquals("bob", sync.peers().get(0).client, "peers exclude self");
                assertEquals(2, sync.peers().get(0).page);
                assertEquals(1.5, sync.peers().get(0).cursor[0]);

                sync.setPresence(4, new double[] {5, 6});
                assertEquals("{\"client\":\"me\",\"name\":\"Me Too\",\"color\":\"\",\"page\":4,\"cursor\":{\"x\":5,\"y\":6}}", SyncJson.write(server.presence.get(0)));

                byte[] pdf = sync.downloadDocument();
                assertTrue(new String(pdf, StandardCharsets.US_ASCII).startsWith("%PDF"));
                assertEquals(42, sync.seq(), "document download sets seq");
            } finally {
                sync.close();
            }
            assertEquals(NexPdfSync.Status.CLOSED, sync.status());
        }
    }

    @Test
    void flushOverPost() throws Exception {
        try (FakeServer server = new FakeServer()) {
            StubEngine engine = new StubEngine();
            NexPdfSync.Options o = new NexPdfSync.Options(server.url());
            o.clientId = "me";
            o.flushIntervalMs = 0;
            List<String> pushed = new CopyOnWriteArrayList<>();
            NexPdfSync sync = new NexPdfSync(engine, o, new NexPdfSync.Listener() {
                @Override public void onPushed(String r) { pushed.add(r); }
            });
            assertNull(sync.flush(), "nothing to push");
            assertTrue(server.pushes.isEmpty());
            engine.edit("x1");
            engine.edit("x2");
            String r = sync.flush();
            assertEquals("[\"x1\",\"x2\"]", SyncJson.write(SyncJson.parseObject(r).get("applied")));
            assertEquals(2, sync.pushedClock());
            assertEquals(1, pushed.size());
            assertNull(sync.flush(), "already pushed");
            engine.edit("x3");
            server.failPush = true;
            IOException e = assertThrows(IOException.class, sync::flush);
            assertTrue(e.getMessage().contains("HTTP 500") && e.getMessage().contains("boom"), e.getMessage());
            assertEquals(2, sync.pushedClock(), "failed push is not counted");
            server.failPush = false;
            r = sync.flush();
            assertEquals("[\"x3\"]", SyncJson.write(SyncJson.parseObject(r).get("applied")));
            assertEquals(3, sync.pushedClock());
        }
    }

    @Test
    void reconnectHelloResetAndFatal() throws Exception {
        try (FakeServer server = new FakeServer()) {
            NexPdfSync.Options o = new NexPdfSync.Options(server.url());
            o.clientId = "me";
            o.flushIntervalMs = 0;
            o.reconnectDelayMs = 20;
            o.transport = NexPdfSync.Transport.SSE;
            List<NexPdfSync.Status> statuses = new CopyOnWriteArrayList<>();
            NexPdfSync sync = new NexPdfSync(new StubEngine(), o, new NexPdfSync.Listener() {
                @Override public void onStatus(NexPdfSync.Status s) { statuses.add(s); }
            });
            try {
                sync.connect();
                server.send(0, "hello", "{\"seq\":0}");
                assertTrue(sync.awaitOnline(5000), "online");
                server.send(0, "changes", "{\"client\":\"bob\",\"seq\":8,\"changes\":[]}");
                until(() -> sync.seq() == 8, "seq 8");
                server.streams.get(0).add("END");
                server.send(1, "hello", "{\"seq\":8}");
                until(() -> sync.status() == NexPdfSync.Status.ONLINE && statuses.size() >= 5, "online again");
                assertTrue(server.streamQueries.get(1).startsWith("since=8&"), "resumes from seq: " + server.streamQueries.get(1));
                assertEquals(List.of(NexPdfSync.Status.CONNECTING, NexPdfSync.Status.ONLINE, NexPdfSync.Status.OFFLINE,
                    NexPdfSync.Status.CONNECTING, NexPdfSync.Status.ONLINE), statuses.subList(0, 5));
                assertTrue(server.wsAttempts.isEmpty(), "forced SSE never tries the socket");

                // The server restarted its log below our seq: catch up from 0 on the next connection.
                server.streams.get(1).add("END");
                server.send(2, "hello", "{\"seq\":2}");
                until(() -> sync.seq() == 0, "seq reset");
                server.streams.get(2).add("END");
                until(() -> server.streamQueries.size() == 4, "fourth stream");
                assertTrue(server.streamQueries.get(3).startsWith("since=0&"), server.streamQueries.get(3));
            } finally {
                sync.close();
            }

            server.streamStatus = 401;
            o.transport = NexPdfSync.Transport.AUTO;
            List<Throwable> errors = new CopyOnWriteArrayList<>();
            NexPdfSync denied = new NexPdfSync(new StubEngine(), o, new NexPdfSync.Listener() {
                @Override public void onError(Throwable e) { errors.add(e); }
            });
            int before = server.streamQueries.size();
            java.util.concurrent.CompletableFuture<Void> f = denied.connect();
            assertFalse(denied.awaitOnline(5000), "rejected token never goes online");
            assertTrue(f.isCompletedExceptionally());
            assertEquals(NexPdfSync.Status.CLOSED, denied.status(), "401 closes the client");
            assertTrue(errors.get(0).getMessage().contains("HTTP 401"), String.valueOf(errors));
            Thread.sleep(100);
            assertEquals(before + 1, server.streamQueries.size(), "a rejected token is not retried");
        }
    }

    @Test
    void webSocketTransport() throws Exception {
        try (FakeSocketServer ws = new FakeSocketServer()) {
            StubEngine engine = new StubEngine();
            NexPdfSync.Options o = new NexPdfSync.Options(ws.url());
            o.clientId = "me";
            o.name = "Ana";
            o.color = "#FF0000";
            o.token = "nxt_2";
            o.flushIntervalMs = 0;
            o.reconnectDelayMs = 20;
            List<String> remote = new CopyOnWriteArrayList<>();
            NexPdfSync sync = new NexPdfSync(engine, o, new NexPdfSync.Listener() {
                @Override public void onRemote(String report, int n) { remote.add(report); }
            });
            try {
                sync.connect();
                until(() -> ws.current != null, "socket");
                ws.sendEvent("hello", "{\"seq\":1,\"transport\":\"websocket\"}");
                assertTrue(sync.awaitOnline(5000));
                assertEquals(NexPdfSync.Transport.WEBSOCKET, sync.transport());
                Map<String, String> h = ws.handshakes.get(0);
                assertEquals("/s/abc/api/sync/ws?since=0&client=me&name=Ana&color=%23FF0000", h.get(":path"));
                assertEquals("nexpdf-sync, bearer.nxt_2", h.get("sec-websocket-protocol"));
                assertEquals("Bearer nxt_2", h.get("authorization"));
                assertEquals("me", h.get("x-client"));

                ws.sendEvent("changes", "{\"client\":\"bob\",\"seq\":4,\"changes\":[" + SyncJson.write(change("b1", "bob", 2, false)) + ","
                    + SyncJson.write(change("m1", "me", 1, false)) + "]}");
                until(() -> sync.seq() == 4 && remote.size() == 1, "remote over the socket");
                assertEquals(1, SyncJson.arr(engine.applied.get(0).get("changes")).size(), "echo skipped");

                // A push goes over the socket and is answered by "pushed" with its id.
                engine.edit("p1");
                java.util.concurrent.CompletableFuture<String> push = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                    try {
                        return sync.flush();
                    } catch (IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                });
                Map<String, Object> msg = SyncJson.parseObject(ws.received.poll(5, TimeUnit.SECONDS));
                assertEquals("push", msg.get("type"));
                assertEquals("p1", SyncJson.obj(SyncJson.arr(SyncJson.obj(msg.get("changes")).get("changes")).get(0)).get("id"));
                ws.sendEvent("pushed", "{\"id\":" + msg.get("id") + ",\"status\":200,\"ok\":true,\"seq\":5,\"applied\":[\"p1\"],\"conflicts\":[]}");
                String r = push.get(5, TimeUnit.SECONDS);
                assertTrue(r.contains("\"applied\":[\"p1\"]"), r);
                assertEquals(1, sync.pushedClock());

                // A refused push (status 403) is an error and is not counted.
                engine.edit("p2");
                java.util.concurrent.CompletableFuture<String> refused = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                    try {
                        return sync.flush();
                    } catch (IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                });
                msg = SyncJson.parseObject(ws.received.poll(5, TimeUnit.SECONDS));
                ws.sendEvent("pushed", "{\"id\":" + msg.get("id") + ",\"status\":403,\"ok\":false,\"error\":\"read-only\"}");
                java.util.concurrent.ExecutionException e = assertThrows(java.util.concurrent.ExecutionException.class, () -> refused.get(5, TimeUnit.SECONDS));
                assertTrue(e.getCause().getMessage().contains("HTTP 403 read-only"), e.getCause().getMessage());
                assertEquals(1, sync.pushedClock());

                sync.setPresence(3, null);
                msg = SyncJson.parseObject(ws.received.poll(5, TimeUnit.SECONDS));
                assertEquals("{\"type\":\"presence\",\"client\":\"me\",\"name\":\"Ana\",\"color\":\"#FF0000\",\"page\":3,\"cursor\":null}", SyncJson.write(msg));

                // A socket that was online reconnects as a socket, from the last seq.
                ws.drop();
                until(() -> ws.handshakes.size() == 2, "reconnect");
                assertTrue(ws.handshakes.get(1).get(":path").contains("since=4&"), ws.handshakes.get(1).get(":path"));
                until(() -> ws.current != null && ws.current.isConnected() && !ws.current.isClosed(), "new socket");
                ws.sendEvent("hello", "{\"seq\":4}");
                until(() -> sync.status() == NexPdfSync.Status.ONLINE && sync.transport() == NexPdfSync.Transport.WEBSOCKET, "online again");
            } finally {
                sync.close();
            }
        }
    }

    @Test
    void forcedWebSocketRefusalIsFinal() throws Exception {
        try (FakeSocketServer ws = new FakeSocketServer()) {
            ws.refuseStatus = 403;
            NexPdfSync.Options o = new NexPdfSync.Options(ws.url());
            o.flushIntervalMs = 0;
            o.reconnectDelayMs = 20;
            o.transport = NexPdfSync.Transport.WEBSOCKET;
            List<Throwable> errors = new CopyOnWriteArrayList<>();
            NexPdfSync sync = new NexPdfSync(new StubEngine(), o, new NexPdfSync.Listener() {
                @Override public void onError(Throwable e) { errors.add(e); }
            });
            assertFalse(sync.awaitOnline(0));
            sync.connect();
            assertFalse(sync.awaitOnline(5000));
            assertEquals(NexPdfSync.Status.CLOSED, sync.status());
            assertTrue(errors.get(0).getMessage().contains("HTTP 403"), String.valueOf(errors));
            Thread.sleep(100);
            assertEquals(1, ws.handshakes.size(), "not retried");
            assertNotNull(sync.clientId);
            assertEquals(36, sync.clientId.length(), "random UUID client id");
        }
    }
}
