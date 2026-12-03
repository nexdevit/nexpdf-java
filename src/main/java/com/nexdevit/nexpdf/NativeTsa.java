package com.nexdevit.nexpdf;

import com.sun.jna.Callback;
import com.sun.jna.Library;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import java.util.Map;

/**
 * Hand-written JNA binding of {@code nexpdf_set_tsa_callback} (function pointers are not generated
 * into {@link NativeLib}). Internal: use {@link NexPdf#setTsaCallback}.
 */
public interface NativeTsa extends Library {
    NativeTsa INSTANCE = Native.load(Internal.libraryName(), NativeTsa.class,
            Map.of(Library.OPTION_STRING_ENCODING, "UTF-8"));

    /** {@code int32_t (*)(const uint8_t *request, size_t len, void *user_data, const uint8_t **out_token, size_t *out_len)}. */
    interface TsaCallback extends Callback {
        int invoke(Pointer request, long len, Pointer userData, Pointer outToken, Pointer outLen);
    }

    void nexpdf_set_tsa_callback(TsaCallback callback, Pointer userData);
}
