# NexPDF for Java (`com.nexdevit:nexpdf`)

> This repository holds the open-source (MIT) bindings of **NexPDF**, a commercial PDF SDK.
> The NexPDF engine it calls is proprietary and distributed separately as binaries; viewing works
> without a key, and every other feature needs a NexPDF license key. The engine for each release is
> attached to this repository's [Releases](../../releases). Synced from the NexPDF source tree at
> commit `6b89202`.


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
gradle publishToMavenLocal            # com.nexdevit:nexpdf:1.0.0 in ~/.m2
```

```kotlin
dependencies { implementation("com.nexdevit:nexpdf:1.0.0") }   // brings net.java.dev.jna:jna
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
`$NEXPDF_APP_ID`, default `sdk-tests`).
