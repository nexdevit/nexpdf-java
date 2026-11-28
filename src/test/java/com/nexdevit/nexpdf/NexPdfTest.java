package com.nexdevit.nexpdf;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * End-to-end test against the native library. The licensed part runs when NEXPDF_LICENSE holds a key or a
 * license.xml path (platform $NEXPDF_PLATFORM, default "server"; app id $NEXPDF_APP_ID, default "sdk-tests").
 */
class NexPdfTest {
    @Test
    void endToEnd() throws Exception {
        assertFalse(NexPdf.version().isEmpty());
        Path fixture = Path.of(System.getenv("NEXPDF_FIXTURE"));
        NexPdfDocument doc = NexPdfDocument.open(fixture);
        try (doc) {
            assertEquals(1, doc.pageCount());
            assertTrue(doc.extractPageText(0).contains("Relatório"));
            byte[] png = doc.renderPagePng(0, 72);
            assertEquals((byte) 0x89, png[0]);
            assertTrue(doc.pageWidth(0) > 100);
            assertTrue(doc.searchJson("Relatório").startsWith("["));
            assertTrue(new String(doc.saveBytes(), 0, 4, StandardCharsets.ISO_8859_1).equals("%PDF"));
            assertTrue(new String(doc.saveLinearized(), 0, 2048, StandardCharsets.ISO_8859_1).contains("/Linearized"));
            NexPdfException font = assertThrows(NexPdfException.class, () -> NexPdf.registerStandardFont("x".getBytes()));
            assertTrue(font.getMessage().contains("font"));
            assertThrows(NexPdfException.class, () -> NexPdfDocument.openBytes("not a pdf".getBytes()));

            String key = System.getenv("NEXPDF_LICENSE");
            if (key == null || key.isEmpty()) {
                NexPdfException e = assertThrows(NexPdfException.class, () -> doc.addWatermark("DRAFT"));
                assertTrue(e.getMessage().contains("license"));
                Assumptions.abort("set NEXPDF_LICENSE to run the licensed part");
            }
            if (Files.isRegularFile(Path.of(key))) key = Files.readString(Path.of(key));
            NexPdfException bad = assertThrows(NexPdfException.class, () -> NexPdf.activateLicense("garbage", "server", "x"));
            assertTrue(bad.code() < 0);
            assertTrue(NexPdf.activateLicense(key, env("NEXPDF_PLATFORM", "server"), env("NEXPDF_APP_ID", "sdk-tests")) >= 1);
            assertTrue(NexPdf.isLicensed("editor"));
            assertEquals(1, doc.addBlankPage());
            try (NexPdfDocument first = doc.extractPages(new int[] {0})) {
                assertEquals(1, first.pageCount());
                assertEquals(1, doc.appendDocument(first));
            }
            assertEquals(3, doc.pageCount());
            doc.setMetadata("Relatório SDK", null, null, null);
            assertTrue(doc.metadataJson().contains("Relatório SDK"));
            assertEquals(1, doc.addWatermark("DRAFT"));
            doc.encryptAes256("user", "owner");
            byte[] locked = doc.saveBytes();
            assertThrows(NexPdfException.class, () -> NexPdfDocument.openBytes(locked));
            try (NexPdfDocument again = NexPdfDocument.openBytes(locked, "user")) {
                assertEquals(3, again.pageCount());
            }
            try (NexPdfDocument html = NexPdfDocument.fromHtml("<h1>Olá</h1>")) {
                assertEquals(1, html.pageCount());
            }
            try (NexPdfDocument book = NexPdfDocument.open(fixture.resolveSibling("book.epub"))) {
                assertTrue(book.pageCount() >= 1);
            }
            try (NexPdfDocument comic = NexPdfDocument.open(fixture.resolveSibling("comic.cbz"))) {
                assertEquals(2, comic.pageCount());
            }
        }
        assertThrows(IllegalStateException.class, doc::pageCount);
    }

    @Test
    void zipRouting() throws Exception {
        Path dir = Path.of(System.getenv("NEXPDF_FIXTURE")).getParent();
        assertTrue(ZipKind.isEbook(Files.readAllBytes(dir.resolve("book.epub"))));
        assertTrue(ZipKind.isEbook(Files.readAllBytes(dir.resolve("comic.cbz"))));
        assertFalse(ZipKind.isEbook(Files.readAllBytes(dir.resolve("office.docx"))));
        assertTrue(ZipKind.isZip(Files.readAllBytes(dir.resolve("office.docx"))));
        assertFalse(ZipKind.isEbook(Files.readAllBytes(dir.resolve("sample.pdf"))));
    }

    private static String env(String name, String fallback) {
        String v = System.getenv(name);
        return v == null || v.isEmpty() ? fallback : v;
    }
}
