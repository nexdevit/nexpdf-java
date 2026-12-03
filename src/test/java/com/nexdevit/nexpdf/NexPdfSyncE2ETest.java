package com.nexdevit.nexpdf;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * {@link NexPdfSync} with the real engine (libnexpdf_ffi) against a running NexPDF WebViewer server:
 * WebSocket and SSE clients, annotation and page changes, presence, a late SSE client, equal
 * snapshots. Run by {@code scripts/sync-e2e.sh java}, which starts the server and sets
 * {@code NEXPDF_SYNC_E2E_URL} (and {@code NEXPDF_SYNC_E2E_LICENSE}, the trial key).
 */
class NexPdfSyncE2ETest {
    private static void until(String what, Callable<Boolean> cond) throws Exception {
        for (int i = 0; i < 1000; i++) {
            if (cond.call()) return;
            Thread.sleep(20);
        }
        fail("timed out waiting for " + what);
    }

    static final class Client {
        final NexPdfDocument doc;
        final NexPdfSync sync;

        Client(String url, String id, NexPdfSync.Transport transport) throws Exception {
            NexPdfSync.Options o = new NexPdfSync.Options(url);
            o.clientId = id;
            o.name = id;
            o.flushIntervalMs = 0;
            o.reconnectDelayMs = 200;
            o.transport = transport;
            // Download first (it sets seq), then attach the opened document.
            NexPdfSync.Engine none = new NexPdfSync.Engine() {
                @Override public void setClientId(String c) {}
                @Override public String exportLocalJson(long s) { return "{\"changes\":[]}"; }
                @Override public String applyJson(String j) { return "{}"; }
            };
            sync = new NexPdfSync(none, o, new NexPdfSync.Listener() {
                @Override public void onError(Throwable e) { System.err.println("sync " + id + ": " + e); }
            });
            doc = NexPdfDocument.openBytes(sync.downloadDocument());
            assertTrue(sync.seq() >= 0);
            sync.attach(doc);
            sync.connect().get(20, TimeUnit.SECONDS);
        }

        int pages() {
            synchronized (sync.lock) {
                return doc.pageCount();
            }
        }

        long rotation(int page) {
            synchronized (sync.lock) {
                return SyncJson.num(SyncJson.parseObject(doc.pageViewJson(page)).get("rotation"), -1);
            }
        }

        boolean hasAnnotation(int page, String contents) {
            synchronized (sync.lock) {
                for (Object o : SyncJson.arr(SyncJson.parse(doc.annotationsJson(page)))) {
                    if (contents.equals(SyncJson.obj(o).get("contents"))) return true;
                }
                return false;
            }
        }

        List<String> state() {
            synchronized (sync.lock) {
                List<String> out = new ArrayList<>();
                for (Object o : SyncJson.arr(SyncJson.parseObject(doc.syncSnapshotJson()).get("changes"))) {
                    Map<String, Object> c = SyncJson.obj(o);
                    out.add(c.get("id") + " " + SyncJson.write(c.get("version")) + " " + c.get("deleted") + " " + c.get("hash"));
                }
                Collections.sort(out);
                return out;
            }
        }

        void close() {
            sync.close();
            doc.close();
        }
    }

    @Test
    void realEngineAgainstServer() throws Exception {
        String url = System.getenv("NEXPDF_SYNC_E2E_URL");
        Assumptions.assumeTrue(url != null && !url.isEmpty(), "set NEXPDF_SYNC_E2E_URL (scripts/sync-e2e.sh java)");
        String license = System.getenv("NEXPDF_SYNC_E2E_LICENSE");
        if (license != null && !license.isEmpty()) {
            String key = Files.isRegularFile(Path.of(license)) ? Files.readString(Path.of(license)) : license;
            assertTrue(NexPdf.activateLicense(key.trim(), "server", "nexpdf-webviewer") >= 1);
        }
        Client alice = new Client(url, "alice-java", NexPdfSync.Transport.AUTO);
        Client bob = new Client(url, "bob-java", NexPdfSync.Transport.WEBSOCKET);
        Client carol = null;
        try {
            assertEquals(NexPdfSync.Transport.WEBSOCKET, alice.sync.transport(), "AUTO picks the socket");
            assertEquals(NexPdfSync.Transport.WEBSOCKET, bob.sync.transport());
            int pages0 = alice.pages();

            // Alice annotates, rotates page 0 and adds a page; Bob gets all three over his socket.
            synchronized (alice.sync.lock) {
                assertEquals(1, alice.doc.addAnnotation(0, "Square", "#FF0000", 1, "from java", 50, 50, 150, 120));
                assertEquals(1, alice.doc.rotatePage(0, 90));
                assertEquals(1, alice.doc.addBlankPage());
            }
            String pushed = alice.sync.flush();
            assertNotNull(pushed);
            assertTrue(SyncJson.arr(SyncJson.parseObject(pushed).get("errors")).isEmpty(), pushed);
            until("Bob has Alice's edits", () -> bob.pages() == pages0 + 1 && bob.rotation(0) == 90 && bob.hasAnnotation(0, "from java"));

            // Bob deletes the new page; Alice follows.
            synchronized (bob.sync.lock) {
                assertEquals(1, bob.doc.deletePage(pages0));
            }
            assertNotNull(bob.sync.flush());
            until("Alice lost the page", () -> alice.pages() == pages0);

            // Presence over the socket.
            bob.sync.setPresence(0, new double[] {10, 20});
            until("Alice sees Bob", () -> alice.sync.peers().stream().anyMatch(p -> p.client.equals("bob-java") && p.cursor != null && p.cursor[1] == 20));

            // A late SSE client catches up and pushes over POST.
            Client c = carol = new Client(url, "carol-java", NexPdfSync.Transport.SSE);
            assertEquals(NexPdfSync.Transport.SSE, c.sync.transport());
            until("Carol caught up", () -> c.pages() == pages0 && c.rotation(0) == 90 && c.hasAnnotation(0, "from java"));
            synchronized (c.sync.lock) {
                assertEquals(1, c.doc.rotatePage(0, 180));
            }
            assertNotNull(c.sync.flush());
            until("the rotation reached the socket clients", () -> alice.rotation(0) == 270 && bob.rotation(0) == 270);
            until("Bob sees Carol over SSE presence", () -> {
                c.sync.setPresence(0, new double[] {1, 2});
                return bob.sync.peers().stream().anyMatch(p -> p.client.equals("carol-java"));
            });

            until("equal snapshots", () -> alice.state().equals(bob.state()) && alice.state().equals(c.state()));
            assertFalse(alice.state().isEmpty());
            System.out.println("NexPdfSyncE2ETest: " + alice.state().size() + " records equal on 3 clients");
        } finally {
            alice.close();
            bob.close();
            if (carol != null) carol.close();
        }
    }
}
