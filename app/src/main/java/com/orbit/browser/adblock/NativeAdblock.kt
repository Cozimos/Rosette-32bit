package com.orbit.browser.adblock

/**
 * JNI surface to the Brave adblock engine in `libadblock_jni.so`.
 * The signatures here must match `rust/adblock-jni/src/lib.rs` exactly.
 */
internal object NativeAdblock {

    /** If the library cannot be loaded the app must not crash; blocking is disabled. */
    /** Why the library did not load (shown in Settings), or null. */
    @Volatile
    var loadError: String? = null
        private set

    val available: Boolean = try {
        System.loadLibrary("adblock_jni")
        true
    } catch (t: Throwable) {
        loadError = t.javaClass.simpleName + ": " + (t.message ?: "").take(160)
        false
    }

    // nativeMatch bit mask -- same as the constants in lib.rs.
    const val MATCHED = 1
    const val EXCEPTION = 1 shl 1
    const val IMPORTANT = 1 shl 2
    const val REDIRECT = 1 shl 3

    // nativeCosmetic array indices
    const val COS_CSS = 0
    const val COS_SCRIPT = 1
    const val COS_PROCEDURAL = 2
    const val COS_GENERICHIDE = 3

    // List text and the engine cache never enter the Java heap: only file
    // paths are passed, reading/writing is done on the native side (see lib.rs).
    external fun nativeNewFromFiles(paths: Array<String>, extra: String, optimize: Boolean): Long
    external fun nativeFromCacheFile(path: String): Long
    external fun nativeSerializeToFile(handle: Long, path: String): Boolean
    external fun nativeFree(handle: Long)

    /** [method] HTTP method ("GET", "POST", ...); `$method=` rules look at it. */
    external fun nativeMatch(
        handle: Long,
        url: String,
        sourceUrl: String,
        requestType: String,
        method: String
    ): Int

    /**
     * Details of a request that [nativeMatch] flagged: `[0]` redirect resource as a
     * `data:` URL, `[1]` URL after `$removeparam`, `[2]` `$csp` directives; each `""` if none.
     * A prebuilt `.so` from before this call lacks the symbol (see [AdblockEngine.detail]).
     */
    external fun nativeNetworkDetail(
        handle: Long,
        url: String,
        sourceUrl: String,
        requestType: String,
        method: String
    ): Array<String>?

    external fun nativeCosmetic(handle: Long, url: String): Array<String>?
    external fun nativeClassIdCss(
        handle: Long,
        classes: Array<String>,
        ids: Array<String>,
        exceptions: Array<String>
    ): Array<String>?

    external fun nativeLoadResources(handle: Long, json: String): Boolean
    external fun nativeLoadBundledResources(handle: Long): Boolean

    /** Returns free pages held by the native allocator to the system (`mallopt(M_PURGE)`). */
    external fun nativeReleaseFreeMemory()

    /**
     * Sorted 64-bit digest table (little-endian) of the pure `||host^` rules in the filter
     * text. Details: `rust/adblock-jni/src/hosts.rs`.
     */
    external fun nativeHostsToFile(paths: Array<String>, extra: String, outPath: String): Boolean
}
