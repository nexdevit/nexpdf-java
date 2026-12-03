# NexPDF for Java (`dev.nexpdf:nexpdf`)

> This repository holds the open-source (MIT) bindings of **NexPDF**, a commercial PDF SDK.
> The NexPDF engine it calls is proprietary and distributed separately as binaries; viewing works
> without a key, and every other feature needs a NexPDF license key. The engine for each release is
> attached to this repository's [Releases](../../releases). Synced from the NexPDF source tree at
> commit `b61e37f`.


The NexPDF engine for Java 17+ through JNA. All 121 functions of the C ABI
(`crates/nexpdf-ffi/include/nexpdf.h`) are available, generated from the header by
`scripts/gen_sdks.py`: those that take a document are methods of `NexPdfDocument`, the rest are
static methods of `NexPdf`. Options and results are the same JSON strings as in every NexPDF SDK.
(Android apps use `sdks/android`, which bundles the library and the JNI layer.)

## Native library

```bash
cargo build --release -p nexpdf-ffi
```

JNA finds `libnexpdf_ffi` through `-Dnexpdf.library.path=<file>` or `$NEXPDF_LIB_PATH` (a full
file path), `jna.library.path`, the system path, or inside the jar: put the libraries in
`src/main/resources/<platform>/` (`darwin-aarch64`, `darwin-x86-64`, `linux-x86-64`,
`linux-aarch64`, `win32-x86-64`) before `gradle jar` to ship one jar for every platform.

## Build

```bash
cd sdks/java && gradle build          # jar, sources and javadoc jars; runs the tests
gradle publishToMavenLocal            # dev.nexpdf:nexpdf:1.1.1 in ~/.m2
```

```kotlin
dependencies { implementation("dev.nexpdf:nexpdf:1.1.1") }   // brings net.java.dev.jna:jna
```

## Quick start

```java
import com.nexdevit.nexpdf.*;
import java.nio.file.*;

NexPdf.activateLicense(Files.readString(Path.of("license.xml")), "server", "com.acme.app");

try (NexPdfDocument doc = NexPdfDocument.open(Path.of("contract.pdf"))) {
    System.out.println(doc.pageCount() + " pages, " + doc.pageWidth(0) + " pt wide");
    Files.write(Path.of("page1.png"), doc.renderPagePng(0, 144));
    System.out.println(doc.extractPageText(0));
    doc.fillFormField("quantity", "4");          // runs keystroke, validate and calculate scripts
    doc.addWatermark("DRAFT");
    doc.save(Path.of("out.pdf"), true);          // linearized (Fast Web View)
}

try (NexPdfDocument pdf = NexPdfDocument.fromHtml("<h1>Invoice</h1>")) { /* … */ }
String report = NexPdf.verifySignaturesJson(Files.readAllBytes(Path.of("signed.pdf")));
```

## Collaboration sync

`NexPdfSync` connects a document to a NexPDF WebViewer sync endpoint (protocol in
`crates/nexpdf-annot/SYNC.md`), like the web, Node.js, Swift and Android clients: WebSocket
(`java.net.http.WebSocket`), else Server-Sent Events + POST; remote changes are merged into the
document, local ones pushed every second (or on `flush()`), reconnecting with backoff (never on
401/402/403/404).

```java
NexPdfSync.Options o = new NexPdfSync.Options("https://host/s/abc");
o.token = "nxt_…"; o.name = "Ana";                   // transport AUTO | WEBSOCKET | SSE
NexPdfDocument doc = NexPdfDocument.openBytes(downloadedPdf);  // or sync.downloadDocument(), then attach(doc)
NexPdfSync sync = new NexPdfSync(doc, o, listener);
sync.connect().get(20, TimeUnit.SECONDS);            // completes on the server's hello
synchronized (sync.lock) { doc.rotatePage(0, 90); }  // the document is not thread-safe: use the lock
sync.flush();                                        // push now (also every flushIntervalMs)
sync.setPresence(0, new double[] {100, 200});
sync.close();
```

`NexPdfSync.Engine` (set client id, export local changes, apply changes) is what the client calls;
`NexPdfSync.Engine.of(doc)` wraps a document, tests pass a stub.

## Time-stamp authority callback

```java
NexPdf.setTsaCallback(request -> companyTsa.timestamp(request));   // DER TimeStampReq -> TimeStampResp/Token
byte[] signed = doc.signPkcs12(p12, pw, "{\"level\":\"B-T\"}");      // no tsa_url needed
NexPdf.clearTsaCallback();
```

Used when no `"tsa_url"` is given (document time-stamps, and signing with level B-T, B-LT or
B-LTA). An exception or empty answer fails the call with "TSA callback failed (code N)".

## Conventions

- Failures throw the unchecked `NexPdfException` with the engine's message;
  `activateLicense` sets `code()` (-1 … -7) for a rejected key.
- `size_t` parameters are `long`, `uint32_t` are `int`, byte buffers `byte[]`, page lists `int[]`;
  `null` passes NULL for optional strings.
- Close documents with try-with-resources; an unreachable document is freed by a `Cleaner`. Use a
  closed document and you get `IllegalStateException`. One document per thread at a time;
  `doc.copy()` gives an independent copy.
- Without a license the SDK is view-only and renders carry a watermark;
  `NexPdf.licenseStatusJson()` and `NexPdf.isLicensed("forms")` tell what is unlocked.

## Tests

`gradle test` uses the repository's `target/release`. The licensed half runs when `NEXPDF_LICENSE`
holds a key or license.xml path (platform `$NEXPDF_PLATFORM`, default `server`; app id
`$NEXPDF_APP_ID`, default `sdk-tests`). `NexPdfSyncTest` needs no library (scripted servers, stub
engine). `NexPdfTsaCallbackTest` runs when `NEXPDF_MOCK_PKI` is the
`target/debug/examples/mock_pki_server` test TSA and `NEXPDF_LICENSE` is set (app id default
`nexpdf-webviewer`, the trial key's). `scripts/sync-e2e.sh java` runs `NexPdfSyncE2ETest`: three
clients with the real engine against a local WebViewer server.
