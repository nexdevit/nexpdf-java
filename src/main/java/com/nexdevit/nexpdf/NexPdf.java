package com.nexdevit.nexpdf;

import com.sun.jna.Memory;
import com.sun.jna.Native;
import java.util.function.Function;

/**
 * Library-wide functions: licensing, version, and every C function that does not take a document
 * (signature verification, LTV, external signing, fonts, converters; see {@link GeneratedFunctions}).
 */
public final class NexPdf extends GeneratedFunctions {
    private NexPdf() {}

    /** Platforms a license can be bound to. */
    public static final String[] PLATFORMS = {"android", "ios", "web", "windows", "macos", "linux", "server"};

    public static String version() {
        return NativeLib.INSTANCE.nexpdf_version();
    }

    /**
     * Activates a license key or license.xml once per process. Returns 2 (licensed) or 1 (trial) and throws
     * {@link NexPdfException} with the negative code otherwise. Without a license the SDK is view-only and
     * rendered pages carry a watermark.
     */
    public static int activateLicense(String keyOrXml, String platform, String appId) {
        Internal.clear();
        int code = NativeLib.INSTANCE.nexpdf_license_activate(keyOrXml, platform, appId);
        if (code < 0) {
            String e = Internal.lastError();
            throw new NexPdfException(e != null ? e : licenseMessage(code), code);
        }
        return code;
    }

    /** Whether the active license unlocks {@code module} (annotations, forms, editor, security, redaction, signatures, conversion, ocr, standards). */
    public static boolean isLicensed(String module) {
        String json = licenseStatusJson();
        int i = json.indexOf("\"modules\"");
        if (i < 0) return false;
        int end = json.indexOf(']', i);
        return end > i && json.substring(i, end).contains("\"" + module + "\"");
    }

    /**
     * Every callback ever registered stays reachable (JNA frees the native trampoline of a collected
     * one): a NexPDF call on another thread may still be running a callback that was just replaced.
     */
    private static final java.util.List<NativeTsa.TsaCallback> TSA_CALLBACKS = new java.util.ArrayList<>();
    /** The last answer per thread: NexPDF copies it when the callback returns, so it must outlive that return. */
    private static final ThreadLocal<Memory> TSA_ANSWER = new ThreadLocal<>();

    /**
     * Registers, process-wide, a time-stamp authority given by the application: {@code tsa} gets the
     * DER RFC 3161 TimeStampReq and returns the DER TimeStampResp or TimeStampToken (for example the
     * body of an {@code application/timestamp-query} POST to the company TSA, or an HSM's answer). It is
     * used when no {@code "tsa_url"} option is given by {@link NexPdfDocument#addDocumentTimestamp},
     * {@link #addDocumentTimestampBytes}, and by signing with {@code "level"} B-T, B-LT or B-LTA. It
     * may run on any thread that calls NexPDF and must not call this method. An exception (or a null or
     * empty answer) fails that NexPDF call with "TSA callback failed (code N)". Replaces an earlier one.
     */
    public static synchronized void setTsaCallback(Function<byte[], byte[]> tsa) {
        if (tsa == null) {
            clearTsaCallback();
            return;
        }
        NativeTsa.TsaCallback cb = (request, len, userData, outToken, outLen) -> {
            try {
                byte[] answer = tsa.apply(request.getByteArray(0, Math.toIntExact(len)));
                if (answer == null || answer.length == 0) return 2;
                Memory m = new Memory(answer.length);
                m.write(0, answer, 0, answer.length);
                TSA_ANSWER.set(m);
                outToken.setPointer(0, m);
                if (Native.SIZE_T_SIZE == 8) outLen.setLong(0, answer.length);
                else outLen.setInt(0, answer.length);
                return 0;
            } catch (Throwable e) {
                return 1;
            }
        };
        TSA_CALLBACKS.add(cb);
        NativeTsa.INSTANCE.nexpdf_set_tsa_callback(cb, null);
    }

    /** Unregisters the callback of {@link #setTsaCallback}: time-stamps need a "tsa_url" again. */
    public static synchronized void clearTsaCallback() {
        NativeTsa.INSTANCE.nexpdf_set_tsa_callback(null, null);
    }

    /** The last error on this thread, or null. */
    public static String lastError() {
        return Internal.lastError();
    }

    private static String licenseMessage(int code) {
        switch (code) {
            case -1: return "malformed license";
            case -2: return "bad signature";
            case -3: return "unsupported license version";
            case -4: return "license expired";
            case -5: return "license not yet valid";
            case -6: return "license is for another platform";
            case -7: return "license is for another app id";
            default: return "license error " + code;
        }
    }
}
