package com.nexdevit.nexpdf;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Real-time collaboration client for a NexPDF WebViewer sync endpoint: WebSocket, or Server-Sent
 * Events + POST when the socket cannot be opened (protocol in crates/nexpdf-annot/SYNC.md). Same
 * behaviour as the web, Node.js, Swift and Android clients: remote changes are merged into the local
 * document (last writer wins per property), local changes are pushed every
 * {@link Options#flushIntervalMs}, and the connection reconnects and resumes from the last sequence.
 * Uses only {@code java.net.http} (no extra dependency).
 *
 * <pre>
 * NexPdfSync.Options o = new NexPdfSync.Options("https://host/s/abc");
 * o.token = "nxt_…"; o.name = "Ana";
 * NexPdfSync sync = new NexPdfSync(doc, o, listener);
 * sync.connect().get(20, TimeUnit.SECONDS);
 * synchronized (sync.lock) { doc.rotatePage(0, 90); }
 * sync.flush();
 * </pre>
 *
 * Engine calls run on the client's own threads while holding {@link #lock}; since a
 * {@link NexPdfDocument} is not thread-safe, make the application's own calls on the same document
 * inside {@code synchronized (sync.lock)} too.
 */
public final class NexPdfSync implements AutoCloseable {
    /** The document operations the client needs (a {@link NexPdfDocument} through {@link #of}). */
    public interface Engine {
        void setClientId(String clientId);
        String exportLocalJson(long sinceVersion);
        String applyJson(String changesJson);

        /** The engine of a document (its generated {@code sync*} methods). */
        static Engine of(NexPdfDocument doc) {
            return new Engine() {
                @Override public void setClientId(String clientId) { doc.syncSetClientId(clientId); }
                @Override public String exportLocalJson(long sinceVersion) { return doc.syncExportLocalJson(sinceVersion); }
                @Override public String applyJson(String changesJson) { return doc.syncApplyJson(changesJson); }
            };
        }
    }

    public enum Status { CONNECTING, ONLINE, OFFLINE, CLOSED }

    /** {@code AUTO}: WebSocket, else SSE + POST (proxies that do not pass upgrades). */
    public enum Transport { AUTO, WEBSOCKET, SSE }

    /** Someone else connected to the same document. */
    public static final class Peer {
        public final String client, name, color, user;
        public final long page;
        /** Cursor in PDF points, or null. */
        public final double[] cursor;

        Peer(Map<String, Object> m) {
            client = SyncJson.str(m.get("client"), "");
            name = SyncJson.str(m.get("name"), "");
            color = SyncJson.str(m.get("color"), "");
            user = SyncJson.str(m.get("user"), "");
            page = SyncJson.num(m.get("page"), 0);
            Map<String, Object> c = SyncJson.obj(m.get("cursor"));
            cursor = c == null ? null : new double[] {SyncJson.dbl(c.get("x"), 0), SyncJson.dbl(c.get("y"), 0)};
        }
    }

    /** Callbacks (all optional). JSON arguments are the engine's / server's reports as text. */
    public interface Listener {
        default void onRemote(String applyReportJson, int changeCount) {}
        default void onPushed(String pushResultJson) {}
        default void onConflict(String conflictsJson) {}
        default void onPresence(List<Peer> peers) {}
        default void onStatus(Status status) {}
        /** The document was replaced on the server: download it again and {@link #attach} it. */
        default void onReload(long seq) {}
        default void onError(Throwable error) {}
    }

    public static final class Options {
        /** Base URL of the viewer session, e.g. {@code https://host/s/<session>}. */
        public final String url;
        /** Default: a random UUID. */
        public String clientId;
        public String name = "";
        public String color = "";
        /** Session token, sent as {@code Authorization: Bearer} (and subprotocol {@code bearer.<token>}). */
        public String token;
        /** Server sequence to resume from (0 = everything since the document was loaded). */
        public long since;
        /** Push interval; 0 = only on {@link #flush()}. */
        public long flushIntervalMs = 1000;
        /** First reconnect delay, doubled after each failure up to 30 s. */
        public long reconnectDelayMs = 1000;
        public int connectTimeoutMs = 15000;
        /** A connection that receives nothing (not even the server's 15 s pings) for this long is reopened. */
        public long idleTimeoutMs = 90_000;
        public Transport transport = Transport.AUTO;
        /** Where listener callbacks run; null = the client's own thread. */
        public Executor callbackExecutor;

        public Options(String url) {
            this.url = url;
        }
    }

    /** Held during every engine call. */
    public final Object lock = new Object();
    public final String clientId;

    private final Object flushLock = new Object();
    private final Object sendLock = new Object();
    private final Options opts;
    private final String base;
    private final Listener listener;
    private final HttpClient http;
    private Engine engine;
    private volatile long seq;
    private volatile long pushedClock;
    private volatile Status status = Status.CLOSED;
    private volatile List<Peer> peers = Collections.emptyList();
    private volatile boolean closed = true;
    private volatile CompletableFuture<Void> online = new CompletableFuture<>();
    private Thread streamThread, flushThread;
    private volatile WebSocket socket;
    private volatile InputStream sseBody;
    private volatile Thread sseReader;
    private volatile BlockingQueue<Object> inbox;
    /** The transport of the current connection (null while not connected). */
    private volatile Transport connected;
    /** The socket never reached hello: {@code AUTO} stays on SSE. */
    private volatile boolean socketFailed;
    private final Map<Long, CompletableFuture<Map<String, Object>>> requests = new ConcurrentHashMap<>();
    private final AtomicLong nextRequest = new AtomicLong(1);

    /** End of a connection in the inbox (error may be null). */
    private static final class End {
        final Throwable error;

        End(Throwable error) {
            this.error = error;
        }
    }

    public NexPdfSync(NexPdfDocument doc, Options options, Listener listener) {
        this(Engine.of(doc), options, listener);
    }

    public NexPdfSync(Engine engine, Options options, Listener listener) {
        this.opts = options;
        this.base = options.url.replaceAll("/+$", "");
        this.clientId = options.clientId != null && !options.clientId.isEmpty() ? options.clientId : UUID.randomUUID().toString();
        this.seq = options.since;
        this.listener = listener != null ? listener : new Listener() {};
        this.engine = engine;
        this.http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofMillis(options.connectTimeoutMs))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();
        synchronized (lock) {
            engine.setClientId(clientId);
        }
    }

    public long seq() { return seq; }
    public long pushedClock() { return pushedClock; }
    public Status status() { return status; }
    public List<Peer> peers() { return peers; }
    /** {@code WEBSOCKET} or {@code SSE} while connected, else null. */
    public Transport transport() { return connected; }

    /**
     * Opens the change stream in the background (reconnecting by itself). The future completes once
     * the server said hello, or exceptionally when the client is closed first (or the token is refused).
     */
    public synchronized CompletableFuture<Void> connect() {
        if (!closed) return online;
        closed = false;
        online = new CompletableFuture<>();
        streamThread = new Thread(this::streamLoop, "nexpdf-sync-stream");
        streamThread.setDaemon(true);
        streamThread.start();
        if (opts.flushIntervalMs > 0) {
            flushThread = new Thread(this::flushLoop, "nexpdf-sync-flush");
            flushThread.setDaemon(true);
            flushThread.start();
        }
        return online;
    }

    /** Waits until the server said hello; false on timeout or when the client closed. */
    public boolean awaitOnline(long timeoutMs) throws InterruptedException {
        try {
            online.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (ExecutionException | TimeoutException | java.util.concurrent.CancellationException e) {
            return false;
        }
        return status == Status.ONLINE;
    }

    /** Stops syncing (pending local edits stay in the document; {@link #flush()} first to send them). */
    @Override
    public void close() {
        close(null);
    }

    private synchronized void close(Throwable why) {
        if (closed && streamThread == null) return;
        closed = true;
        endSession(null);
        if (streamThread != null && streamThread != Thread.currentThread()) streamThread.interrupt();
        if (flushThread != null && flushThread != Thread.currentThread()) flushThread.interrupt();
        streamThread = flushThread = null;
        setStatus(Status.CLOSED);
        online.completeExceptionally(why != null ? why : new IOException("sync client closed"));
    }

    /** Switches to another document (e.g. reopened after {@link Listener#onReload}). */
    public void attach(Engine e) {
        synchronized (lock) {
            engine = e;
            e.setClientId(clientId);
            pushedClock = 0;
        }
    }

    public void attach(NexPdfDocument doc) {
        attach(Engine.of(doc));
    }

    // ── stream ──

    private String streamQuery() {
        StringBuilder q = new StringBuilder("since=").append(seq).append("&client=").append(enc(clientId));
        if (!opts.name.isEmpty()) q.append("&name=").append(enc(opts.name));
        if (!opts.color.isEmpty()) q.append("&color=").append(enc(opts.color));
        return q.toString();
    }

    private boolean hasToken() {
        return opts.token != null && !opts.token.isEmpty();
    }

    /** Aborts the current connection (socket or SSE) and wakes its session loop. */
    private void endSession(Throwable error) {
        WebSocket ws = socket;
        if (ws != null) ws.abort();
        InputStream in = sseBody;
        if (in != null) {
            try {
                in.close();
            } catch (IOException ignored) {
                // already gone
            }
        }
        Thread r = sseReader;
        if (r != null) r.interrupt();
        BlockingQueue<Object> q = inbox;
        if (q != null) q.offer(new End(error));
    }

    /**
     * Reads the inbox of one connection until it ends; returns normally on a clean end and throws on
     * an error or when nothing (not even a ping) arrived for {@link Options#idleTimeoutMs}.
     */
    private void pump(BlockingQueue<Object> q, long[] lastActivity, java.util.function.Consumer<Object> onItem) throws IOException {
        while (!closed) {
            Object item;
            try {
                item = q.poll(250, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                if (closed) return;
                throw new IOException("sync stream interrupted", e);
            }
            if (item == null) {
                if (System.currentTimeMillis() - lastActivity[0] > opts.idleTimeoutMs) throw new IOException("sync stream: no data for " + opts.idleTimeoutMs + " ms");
                continue;
            }
            lastActivity[0] = System.currentTimeMillis();
            if (item instanceof End) {
                Throwable t = ((End) item).error;
                if (t instanceof IOException) throw (IOException) t;
                if (t != null) throw new IOException(t.getMessage(), t);
                return;
            }
            if (item == PING) continue;
            onItem.accept(item);
        }
    }

    private static final Object PING = new Object();

    /** One WebSocket connection; 1 if the server said hello, 0 if not, -1 for a fatal refusal. */
    private int socketSession() {
        boolean[] hello = {false};
        BlockingQueue<Object> q = new LinkedBlockingQueue<>();
        inbox = q;
        try {
            String url = base.replaceFirst("^(?i)http", "ws") + "/api/sync/ws?" + streamQuery();
            WebSocket.Builder b = http.newWebSocketBuilder()
                .connectTimeout(Duration.ofMillis(opts.connectTimeoutMs))
                .header("X-Client", clientId);
            if (hasToken()) {
                b.header("Authorization", "Bearer " + opts.token);
                b.subprotocols("nexpdf-sync", "bearer." + opts.token);
            } else {
                b.subprotocols("nexpdf-sync");
            }
            WebSocket ws;
            try {
                ws = b.buildAsync(URI.create(url), new SocketListener(q)).get(opts.connectTimeoutMs + 5000L, TimeUnit.MILLISECONDS);
            } catch (ExecutionException e) {
                Throwable cause = e.getCause();
                if (cause instanceof WebSocketHandshakeException) {
                    int code = ((WebSocketHandshakeException) cause).getResponse().statusCode();
                    // Without AUTO's SSE fallback a refused token is final, as on the stream.
                    if (opts.transport == Transport.WEBSOCKET && isFatal(code)) {
                        emitError(new IOException("sync socket: HTTP " + code));
                        return -1;
                    }
                }
                return 0;
            } catch (TimeoutException e) {
                return 0;
            }
            socket = ws;
            if (closed) return 0;
            long[] last = {System.currentTimeMillis()};
            pump(q, last, item -> {
                Map<String, Object> m = SyncJson.parseObject((String) item);
                String event = SyncJson.str(m.get("event"), "");
                Map<String, Object> data = SyncJson.obj(m.get("data"));
                if (data == null) data = Collections.emptyMap();
                if (event.equals("pushed")) {
                    CompletableFuture<Map<String, Object>> f = requests.remove(SyncJson.num(data.get("id"), -1));
                    if (f != null) f.complete(data);
                    return;
                }
                if (event.equals("hello")) {
                    hello[0] = true;
                    connected = Transport.WEBSOCKET;
                    setStatus(Status.ONLINE);
                    online.complete(null);
                }
                handle(event, data);
            });
        } catch (IOException | RuntimeException e) {
            if (hello[0] && !closed) emitError(e);
        } catch (InterruptedException e) {
            // closing
        } finally {
            WebSocket ws = socket;
            socket = null;
            connected = null;
            inbox = null;
            if (ws != null) ws.abort();
            IOException gone = new IOException("sync socket closed");
            for (Long id : requests.keySet()) {
                CompletableFuture<Map<String, Object>> f = requests.remove(id);
                if (f != null) f.completeExceptionally(gone);
            }
        }
        return hello[0] ? 1 : 0;
    }

    /** Turns WebSocket callbacks into inbox items (whole text messages, pings, the end). */
    private static final class SocketListener implements WebSocket.Listener {
        private final BlockingQueue<Object> q;
        private final StringBuilder part = new StringBuilder();

        SocketListener(BlockingQueue<Object> q) {
            this.q = q;
        }

        @Override public void onOpen(WebSocket ws) {
            ws.request(1);
        }

        @Override public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            part.append(data);
            if (last) {
                q.offer(part.toString());
                part.setLength(0);
            }
            ws.request(1);
            return null;
        }

        @Override public CompletionStage<?> onBinary(WebSocket ws, ByteBuffer data, boolean last) {
            ws.request(1);
            return null;
        }

        @Override public CompletionStage<?> onPing(WebSocket ws, ByteBuffer message) {
            q.offer(PING); // the implementation answers with a pong by itself
            ws.request(1);
            return null;
        }

        @Override public CompletionStage<?> onPong(WebSocket ws, ByteBuffer message) {
            q.offer(PING);
            ws.request(1);
            return null;
        }

        @Override public CompletionStage<?> onClose(WebSocket ws, int statusCode, String reason) {
            q.offer(new End(null));
            return null;
        }

        @Override public void onError(WebSocket ws, Throwable error) {
            q.offer(new End(error));
        }
    }

    /** One SSE connection; returns normally when it ended, throws on errors (fatal ones close the client). */
    private void sseSession() throws IOException, InterruptedException {
        HttpRequest req = request("/api/sync/stream?" + streamQuery())
            .header("Accept", "text/event-stream")
            .GET()
            .build();
        BlockingQueue<Object> q = new LinkedBlockingQueue<>();
        inbox = q;
        HttpResponse<InputStream> res = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
        InputStream body = res.body();
        sseBody = body;
        try {
            if (closed) return;
            int code = res.statusCode();
            if (code != 200) {
                IOException e = new IOException("sync stream: HTTP " + code);
                if (isFatal(code)) {
                    emitError(e);
                    close(e);
                    return;
                }
                throw e;
            }
            Thread reader = new Thread(() -> {
                SseParser parser = new SseParser((event, data) -> q.offer(new String[] {event, data}));
                try (BufferedReader r = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8))) {
                    for (String line; (line = r.readLine()) != null; ) {
                        q.offer(PING);
                        parser.line(line);
                    }
                    q.offer(new End(null));
                } catch (IOException | RuntimeException e) {
                    q.offer(new End(e));
                }
            }, "nexpdf-sync-sse");
            reader.setDaemon(true);
            sseReader = reader;
            reader.start();
            long[] last = {System.currentTimeMillis()};
            pump(q, last, item -> {
                String[] ev = (String[]) item;
                if (ev[0].equals("hello")) {
                    connected = Transport.SSE;
                    setStatus(Status.ONLINE);
                    online.complete(null);
                }
                handleEvent(ev[0], ev[1]);
            });
        } finally {
            sseBody = null;
            connected = null;
            inbox = null;
            Thread r = sseReader;
            sseReader = null;
            if (r != null) r.interrupt();
            try {
                body.close();
            } catch (IOException ignored) {
                // already gone
            }
        }
    }

    private static boolean isFatal(int code) {
        return code == 401 || code == 402 || code == 403 || code == 404;
    }

    private void streamLoop() {
        long delay = opts.reconnectDelayMs;
        while (!closed) {
            setStatus(Status.CONNECTING);
            if (opts.transport == Transport.WEBSOCKET || (opts.transport == Transport.AUTO && !socketFailed)) {
                int r = socketSession();
                if (closed) return;
                if (r < 0) {
                    close(new IOException("sync socket refused"));
                    return;
                }
                if (r == 0 && opts.transport == Transport.AUTO) {
                    // Upgrades blocked or refused (the SSE request will say why): use SSE.
                    socketFailed = true;
                    continue;
                }
                if (r == 1) delay = opts.reconnectDelayMs;
            } else {
                try {
                    sseSession();
                    delay = opts.reconnectDelayMs;
                } catch (IOException | RuntimeException e) {
                    if (closed) return;
                    emitError(e);
                } catch (InterruptedException e) {
                    if (closed) return;
                }
                if (closed) return;
            }
            setStatus(Status.OFFLINE);
            try {
                Thread.sleep(delay);
            } catch (InterruptedException e) {
                if (closed) return;
            }
            delay = Math.min(delay * 2, 30_000);
        }
    }

    private void flushLoop() {
        while (!closed) {
            try {
                Thread.sleep(opts.flushIntervalMs);
            } catch (InterruptedException e) {
                return;
            }
            if (status != Status.ONLINE) continue;
            try {
                flush();
            } catch (IOException | RuntimeException e) {
                if (!closed) emitError(e);
            }
        }
    }

    /** Handles one server event (public for custom transports and tests). */
    public void handleEvent(String event, String data) {
        Map<String, Object> v;
        try {
            v = SyncJson.parseObject(data);
        } catch (RuntimeException e) {
            emitError(e);
            return;
        }
        handle(event, v);
    }

    private void handle(String event, Map<String, Object> v) {
        switch (event) {
            case "error":
                emitError(new IOException("sync server: " + SyncJson.str(v.get("error"), "error")));
                break;
            case "changes":
                applyRemote(v);
                break;
            case "presence": {
                List<Peer> list = new ArrayList<>();
                for (Object o : SyncJson.arr(v.get("peers"))) {
                    Map<String, Object> m = SyncJson.obj(o);
                    if (m != null && !clientId.equals(m.get("client"))) list.add(new Peer(m));
                }
                List<Peer> p = Collections.unmodifiableList(list);
                peers = p;
                emit(() -> listener.onPresence(p));
                break;
            }
            case "reload": {
                seq = Math.max(seq, SyncJson.num(v.get("seq"), 0));
                long s = seq;
                emit(() -> listener.onReload(s));
                break;
            }
            case "hello": {
                long s = SyncJson.num(v.get("seq"), -1);
                // The server's log restarted below what we saw: catch up from the beginning.
                if (s >= 0 && s < seq) seq = 0;
                break;
            }
            default:
                break;
        }
    }

    /** Merges a batch from the server (skipping this client's own echoes) and advances {@link #seq()}. */
    private void applyRemote(Map<String, Object> set) {
        List<Object> changes = new ArrayList<>();
        for (Object o : SyncJson.arr(set.get("changes"))) {
            Map<String, Object> c = SyncJson.obj(o);
            Map<String, Object> ver = c == null ? null : SyncJson.obj(c.get("version"));
            if (c != null && !(ver != null && clientId.equals(ver.get("client")))) changes.add(c);
        }
        try {
            if (!changes.isEmpty()) {
                Map<String, Object> filtered = new LinkedHashMap<>(set);
                filtered.put("changes", changes);
                String reportJson;
                synchronized (lock) {
                    reportJson = engine.applyJson(SyncJson.write(filtered));
                }
                Map<String, Object> report = SyncJson.parseObject(reportJson);
                List<Object> conflicts = SyncJson.arr(report.get("conflicts"));
                if (!conflicts.isEmpty()) {
                    String cj = SyncJson.write(conflicts);
                    emit(() -> listener.onConflict(cj));
                }
                int n = changes.size();
                emit(() -> listener.onRemote(reportJson, n));
            }
        } catch (RuntimeException e) {
            // Not applied: keep seq, so the batch comes again after a reconnect.
            emitError(e);
            return;
        }
        Object s = set.get("seq");
        if (s instanceof Number) seq = Math.max(seq, ((Number) s).longValue());
    }

    // ── push, presence, document ──

    /** Pushes local changes made since the last push; returns the server's result JSON or null when there were none. */
    public String flush() throws IOException {
        // One push at a time; the document lock is held only while exporting, so remote changes
        // keep being applied while the push is on its way (the socket reply comes after them).
        synchronized (flushLock) {
            Map<String, Object> set;
            long clock;
            synchronized (lock) {
                set = SyncJson.parseObject(engine.exportLocalJson(pushedClock));
                clock = SyncJson.num(set.get("clock"), 0);
                if (SyncJson.arr(set.get("changes")).isEmpty()) {
                    pushedClock = Math.max(pushedClock, clock);
                    return null;
                }
            }
            String body;
            Map<String, Object> result;
            int code;
            WebSocket ws = connected == Transport.WEBSOCKET ? socket : null;
            if (ws != null) {
                long id = nextRequest.getAndIncrement();
                CompletableFuture<Map<String, Object>> reply = new CompletableFuture<>();
                requests.put(id, reply);
                Map<String, Object> msg = new LinkedHashMap<>();
                msg.put("type", "push");
                msg.put("id", id);
                msg.put("changes", set);
                try {
                    sendText(ws, SyncJson.write(msg));
                    result = reply.get(120, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("sync push interrupted", e);
                } catch (ExecutionException | TimeoutException e) {
                    throw new IOException("sync push: " + (e.getCause() != null ? e.getCause().getMessage() : "no reply"), e);
                } finally {
                    requests.remove(id);
                }
                code = (int) SyncJson.num(result.get("status"), 200);
                body = SyncJson.write(result);
            } else {
                HttpResponse<String> res = send(request("/api/sync/push")
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(SyncJson.write(set)))
                    .build());
                body = res.body();
                code = res.statusCode();
                try {
                    result = SyncJson.parseObject(body);
                } catch (RuntimeException e) {
                    result = Collections.emptyMap();
                }
            }
            if (code != 200 || !Boolean.TRUE.equals(result.get("ok"))) {
                throw new IOException(("sync push: HTTP " + code + " " + SyncJson.str(result.get("error"), "")).trim());
            }
            pushedClock = Math.max(pushedClock, clock);
            List<Object> conflicts = SyncJson.arr(result.get("conflicts"));
            if (!conflicts.isEmpty()) {
                String cj = SyncJson.write(conflicts);
                emit(() -> listener.onConflict(cj));
            }
            String pushed = body;
            emit(() -> listener.onPushed(pushed));
            return body;
        }
    }

    /** Shares where this person is: page index and a cursor in PDF points (null = no cursor). */
    public void setPresence(long page, double[] cursor) throws IOException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("client", clientId);
        m.put("name", opts.name);
        m.put("color", opts.color);
        m.put("page", page);
        Map<String, Object> xy = null;
        if (cursor != null) {
            xy = new LinkedHashMap<>();
            xy.put("x", cursor[0]);
            xy.put("y", cursor[1]);
        }
        m.put("cursor", xy);
        WebSocket ws = connected == Transport.WEBSOCKET ? socket : null;
        if (ws != null) {
            Map<String, Object> msg = new LinkedHashMap<>();
            msg.put("type", "presence");
            msg.putAll(m);
            sendText(ws, SyncJson.write(msg));
            return;
        }
        HttpResponse<String> res = send(request("/api/sync/presence")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(SyncJson.write(m)))
            .build());
        if (res.statusCode() != 200) throw new IOException("sync presence: HTTP " + res.statusCode());
    }

    /** The server's current PDF (a fresh starting copy, or after {@link Listener#onReload}); updates {@link #seq()}. */
    public byte[] downloadDocument() throws IOException {
        HttpResponse<byte[]> res;
        try {
            res = http.send(request("/api/sync/document").GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("sync document interrupted", e);
        }
        if (res.statusCode() != 200) throw new IOException("sync document: HTTP " + res.statusCode());
        res.headers().firstValue("X-Sync-Seq").ifPresent(s -> {
            try {
                seq = Long.parseLong(s.trim());
            } catch (NumberFormatException ignored) {
                // keep the current seq
            }
        });
        return res.body();
    }

    // ── plumbing ──

    private HttpRequest.Builder request(String path) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path)).header("X-Client", clientId);
        if (hasToken()) b.header("Authorization", "Bearer " + opts.token);
        if (!path.startsWith("/api/sync/stream")) b.timeout(Duration.ofSeconds(60));
        return b;
    }

    private HttpResponse<String> send(HttpRequest req) throws IOException {
        try {
            return http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("sync request interrupted", e);
        }
    }

    /** java.net.http allows one outstanding send per socket: sends are serialized. */
    private void sendText(WebSocket ws, String text) throws IOException {
        synchronized (sendLock) {
            try {
                ws.sendText(text, true).get(60, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("sync send interrupted", e);
            } catch (ExecutionException | TimeoutException e) {
                throw new IOException("sync socket send: " + (e.getCause() != null ? e.getCause().getMessage() : "timeout"), e);
            }
        }
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private void setStatus(Status s) {
        if (s == status) return;
        status = s;
        emit(() -> listener.onStatus(s));
    }

    private void emitError(Throwable e) {
        emit(() -> listener.onError(e));
    }

    private void emit(Runnable r) {
        Runnable safe = () -> {
            try {
                r.run();
            } catch (RuntimeException e) {
                // a failing listener must not stop syncing
            }
        };
        Executor ex = opts.callbackExecutor;
        if (ex != null) ex.execute(safe);
        else safe.run();
    }

    /** Server-Sent Events line parser (lines without their terminators). */
    public static final class SseParser {
        public interface Handler {
            void onEvent(String event, String data);
        }

        private final Handler handler;
        private String event = "";
        private StringBuilder data;

        public SseParser(Handler handler) {
            this.handler = handler;
        }

        public void line(String line) {
            if (line.isEmpty()) {
                if (data != null) handler.onEvent(event.isEmpty() ? "message" : event, data.toString());
                event = "";
                data = null;
                return;
            }
            if (line.charAt(0) == ':') return;
            int colon = line.indexOf(':');
            String field = colon < 0 ? line : line.substring(0, colon);
            String value = colon < 0 ? "" : line.substring(colon + 1);
            if (value.startsWith(" ")) value = value.substring(1);
            if (field.equals("event")) {
                event = value;
            } else if (field.equals("data")) {
                if (data == null) data = new StringBuilder(value);
                else data.append('\n').append(value);
            }
        }
    }
}
