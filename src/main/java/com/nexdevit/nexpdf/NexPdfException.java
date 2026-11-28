package com.nexdevit.nexpdf;

/** A NexPDF call failed; the message is the engine's last error (for example a missing license module). */
public class NexPdfException extends RuntimeException {
    private final int code;

    public NexPdfException(String message) {
        this(message, 0);
    }

    public NexPdfException(String message, int code) {
        super(message);
        this.code = code;
    }

    /** The negative status of {@link NexPdf#activateLicense}, or 0 for other failures. */
    public int code() {
        return code;
    }
}
