package com.nexdevit.nexpdf;

import com.sun.jna.Pointer;
import java.io.File;
import java.nio.charset.StandardCharsets;

/** Calling conventions shared by every generated method. */
final class Internal {
    private Internal() {}

    /**
     * $NEXPDF_LIB_PATH (or -Dnexpdf.library.path) as a full file path; otherwise "nexpdf_ffi", which JNA
     * finds on jna.library.path, the system path, or in the jar as {@code <os>-<arch>/libnexpdf_ffi.*}.
     */
    static String libraryName() {
        String p = System.getProperty("nexpdf.library.path", System.getenv("NEXPDF_LIB_PATH"));
        if (p != null && !p.isEmpty() && new File(p).isFile()) return new File(p).getAbsolutePath();
        return "nexpdf_ffi";
    }

    static void clear() {
        NativeLib.INSTANCE.nexpdf_clear_error();
    }

    static String lastError() {
        Pointer p = NativeLib.INSTANCE.nexpdf_last_error();
        if (p == null) return null;
        try {
            return p.getString(0, StandardCharsets.UTF_8.name());
        } finally {
            NativeLib.INSTANCE.nexpdf_free_string(p);
        }
    }

    static NexPdfException failure() {
        String e = lastError();
        return new NexPdfException(e != null ? e : "NexPDF call failed");
    }

    static String takeString(Pointer p) {
        if (p == null) throw failure();
        try {
            return p.getString(0, StandardCharsets.UTF_8.name());
        } finally {
            NativeLib.INSTANCE.nexpdf_free_string(p);
        }
    }

    static byte[] takeBytes(NexPdfBytes.ByValue b) {
        if (b.ptr == null || b.len == 0) {
            String e = lastError();
            if (e != null) throw new NexPdfException(e);
            return new byte[0];
        }
        try {
            return b.ptr.getByteArray(0, Math.toIntExact(b.len));
        } finally {
            NativeLib.INSTANCE.nexpdf_free_bytes(b);
        }
    }

    static int checked(int v) {
        String e = lastError();
        if (e != null) throw new NexPdfException(e);
        return v;
    }

    static NexPdfDocument adopt(Pointer p) {
        if (p == null) throw failure();
        return new NexPdfDocument(p);
    }
}
