package com.nexdevit.nexpdf;

import static org.junit.jupiter.api.Assertions.*;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * {@link NexPdf#setTsaCallback} with the test TSA {@code $NEXPDF_MOCK_PKI} (target/debug/examples/mock_pki_server)
 * and a licence from {@code $NEXPDF_LICENSE} (platform $NEXPDF_PLATFORM, default "server"; app id
 * $NEXPDF_APP_ID, default "nexpdf-webviewer", the trial key's app).
 */
class NexPdfTsaCallbackTest {
    private static String env(String name, String dflt) {
        String v = System.getenv(name);
        return v == null || v.isEmpty() ? dflt : v;
    }

    @Test
    void callbackTimestamps() throws Exception {
        String pki = System.getenv("NEXPDF_MOCK_PKI");
        String key = System.getenv("NEXPDF_LICENSE");
        Assumptions.assumeTrue(pki != null && Files.isExecutable(Path.of(pki)), "set NEXPDF_MOCK_PKI to the mock_pki_server example");
        Assumptions.assumeTrue(key != null && !key.isEmpty(), "set NEXPDF_LICENSE");
        if (Files.isRegularFile(Path.of(key))) key = Files.readString(Path.of(key)).trim();
        assertTrue(NexPdf.activateLicense(key, env("NEXPDF_PLATFORM", "server"), env("NEXPDF_APP_ID", "nexpdf-webviewer")) >= 1);

        // The test TSA prints {"base","tsa_url",...} and serves until its stdin closes.
        Process server = new ProcessBuilder(pki).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try {
            String line = new BufferedReader(new InputStreamReader(server.getInputStream(), StandardCharsets.UTF_8)).readLine();
            assertNotNull(line, "mock_pki_server printed nothing");
            String tsaUrl = SyncJson.str(SyncJson.parseObject(line).get("tsa_url"), null);
            assertNotNull(tsaUrl, line);
            HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
            AtomicInteger calls = new AtomicInteger();
            NexPdf.setTsaCallback(request -> {
                calls.incrementAndGet();
                try {
                    HttpResponse<byte[]> res = http.send(HttpRequest.newBuilder(URI.create(tsaUrl))
                        .header("Content-Type", "application/timestamp-query")
                        .POST(HttpRequest.BodyPublishers.ofByteArray(request))
                        .build(), HttpResponse.BodyHandlers.ofByteArray());
                    if (res.statusCode() != 200) throw new IllegalStateException("TSA HTTP " + res.statusCode());
                    return res.body();
                } catch (java.io.IOException | InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            });
            try (NexPdfDocument doc = NexPdfDocument.open(Path.of(System.getenv("NEXPDF_FIXTURE")))) {
                // Without a level signing stays B-B and does not ask the authority.
                byte[] bb = doc.signPkcs12(new byte[0], null, "{\"name\":\"Ana\"}");
                assertEquals(0, calls.get());
                assertTrue(NexPdf.verifySignaturesJson(bb).contains("\"timestamp\":false"));

                byte[] signed = doc.signPkcs12(new byte[0], null, "{\"name\":\"Ana\",\"level\":\"B-T\"}");
                assertEquals(1, calls.get(), "B-T asks the callback once");
                String v = NexPdf.verifySignaturesJson(signed);
                assertTrue(v.contains("\"timestamp\":true") && v.contains("\"timestamp_ok\":true"), v);

                byte[] stamped = NexPdf.addDocumentTimestampBytes(signed, null);
                assertEquals(2, calls.get());
                v = NexPdf.verifySignaturesJson(stamped);
                assertTrue(v.contains("\"document_timestamp\":true"), v);

                // Many calls from several threads: the answer buffer and callback stay valid.
                Thread[] threads = new Thread[4];
                Throwable[] failures = new Throwable[threads.length];
                for (int t = 0; t < threads.length; t++) {
                    int i = t;
                    threads[t] = new Thread(() -> {
                        try {
                            for (int k = 0; k < 3; k++) {
                                String j = NexPdf.verifySignaturesJson(NexPdf.addDocumentTimestampBytes(signed, null));
                                if (!j.contains("\"document_timestamp\":true")) throw new AssertionError(j);
                            }
                        } catch (Throwable e) {
                            failures[i] = e;
                        }
                    });
                    threads[t].start();
                }
                for (Thread t : threads) t.join();
                for (Throwable f : failures) assertNull(f);
                assertEquals(2 + 12, calls.get());

                // An exception in the callback fails the call.
                NexPdf.setTsaCallback(request -> {
                    throw new IllegalStateException("TSA down");
                });
                NexPdfException e = assertThrows(NexPdfException.class, () -> NexPdf.addDocumentTimestampBytes(signed, null));
                assertTrue(e.getMessage().contains("TSA callback failed (code 1)"), e.getMessage());
                NexPdf.setTsaCallback(request -> null);
                e = assertThrows(NexPdfException.class, () -> NexPdf.addDocumentTimestampBytes(signed, null));
                assertTrue(e.getMessage().contains("TSA callback failed"), e.getMessage());

                // Cleared: B-T needs a tsa_url again.
                NexPdf.clearTsaCallback();
                e = assertThrows(NexPdfException.class, () -> doc.signPkcs12(new byte[0], null, "{\"name\":\"Ana\",\"level\":\"B-T\"}"));
                assertTrue(e.getMessage().contains("tsa_url"), e.getMessage());
                e = assertThrows(NexPdfException.class, () -> NexPdf.addDocumentTimestampBytes(signed, null));
                assertTrue(e.getMessage().contains("tsa_url"), e.getMessage());
            }
        } finally {
            NexPdf.clearTsaCallback();
            server.getOutputStream().close();
            server.waitFor(10, java.util.concurrent.TimeUnit.SECONDS);
            server.destroy();
        }
    }
}
