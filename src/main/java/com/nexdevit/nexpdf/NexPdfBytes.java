package com.nexdevit.nexpdf;

import com.sun.jna.Pointer;
import com.sun.jna.Structure;
import java.util.Arrays;
import java.util.List;

/** The C {@code NexPdfBytes} buffer. Internal: the SDK copies it into a {@code byte[]} and frees it. */
public class NexPdfBytes extends Structure {
    public Pointer ptr;
    public long len;

    @Override
    protected List<String> getFieldOrder() {
        return Arrays.asList("ptr", "len");
    }

    /** By-value variant, as the C functions return it. */
    public static class ByValue extends NexPdfBytes implements Structure.ByValue {}
}
