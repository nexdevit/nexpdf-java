package com.nexdevit.nexpdf;

import com.sun.jna.Pointer;
import java.io.IOException;
import java.lang.ref.Cleaner;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * A PDF document. Every C function that takes a document is a method (see {@link GeneratedDocument});
 * options are the same JSON strings as in every NexPDF SDK. Close it (try-with-resources) to free the
 * native memory at once; an unreachable document is freed by a {@link Cleaner}. Not thread-safe: use one
 * document from one thread at a time.
 */
public final class NexPdfDocument extends GeneratedDocument implements AutoCloseable {
    private static final Cleaner CLEANER = Cleaner.create();

    private static final class Handle implements Runnable {
        volatile Pointer ptr;

        Handle(Pointer ptr) {
            this.ptr = ptr;
        }

        @Override
        public void run() {
            Pointer p = ptr;
            ptr = null;
            if (p != null) NativeLib.INSTANCE.nexpdf_free(p);
        }
    }

    private final Handle handle;
    private final Cleaner.Cleanable cleanable;

    NexPdfDocument(Pointer ptr) {
        this.handle = new Handle(ptr);
        this.cleanable = CLEANER.register(this, handle);
    }

    @Override
    Pointer ptr() {
        Pointer p = handle.ptr;
        if (p == null) throw new IllegalStateException("document is closed");
        return p;
    }

    /**
     * Opens a PDF (or a JPEG/PNG/TIFF picture) from bytes; Word, Excel and PowerPoint files, EPUB /
     * FictionBook / XPS books and CBZ comics are converted.
     */
    public static NexPdfDocument openBytes(byte[] data) {
        if (ZipKind.isEbook(data)) return openEbook(data);
        if (ZipKind.isZip(data)) return openOffice(data);
        Internal.clear();
        return Internal.adopt(NativeLib.INSTANCE.nexpdf_open_bytes(data, data.length));
    }

    /**
     * Opens an encrypted PDF with its user or owner password ({@code null} = none). Office files,
     * books and comics are converted as by {@link #openBytes(byte[])}; they carry no PDF password.
     */
    public static NexPdfDocument openBytes(byte[] data, String password) {
        return password == null || ZipKind.isZip(data) ? openBytes(data) : openBytesWithPassword(data, password);
    }

    public static NexPdfDocument open(Path path) throws IOException {
        return openBytes(Files.readAllBytes(path));
    }

    public static NexPdfDocument open(Path path, String password) throws IOException {
        return openBytes(Files.readAllBytes(path), password);
    }

    /** HTML to a new PDF (module: conversion). */
    public static NexPdfDocument fromHtml(String html) {
        return NexPdf.fromHtml(html);
    }

    /** Word / Excel / PowerPoint to a new PDF (module: conversion). */
    public static NexPdfDocument openOffice(byte[] data) {
        return NexPdf.openOffice(data);
    }

    /** EPUB, FictionBook, XPS/OpenXPS or CBZ to a new PDF (module: conversion). */
    public static NexPdfDocument openEbook(byte[] data) {
        return NexPdf.openEbook(data);
    }

    /** JPEG / PNG / TIFF to a new PDF, one page per picture. */
    public static NexPdfDocument openImage(byte[] data) {
        return NexPdf.openImage(data);
    }

    public static NexPdfDocument openBytesWithPassword(byte[] data, String password) {
        return NexPdf.openBytesWithPassword(data, password);
    }

    /** Writes the document; {@code linearized} writes a "Fast Web View" file. */
    public void save(Path path, boolean linearized) throws IOException {
        Files.write(path, linearized ? saveLinearized() : saveBytes());
    }

    public void save(Path path) throws IOException {
        save(path, false);
    }

    /** An independent copy (for undo snapshots or work on another thread). */
    public NexPdfDocument copy() {
        return openBytes(saveBytes());
    }

    public boolean isClosed() {
        return handle.ptr == null;
    }

    @Override
    public void close() {
        cleanable.clean();
    }
}
