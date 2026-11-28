package com.nexdevit.nexpdf;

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
