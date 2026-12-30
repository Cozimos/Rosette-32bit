package com.orbit.browser.adblock

import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * Safe wrapper around the native engine handle.
 *
 * While `shouldInterceptRequest` is called from several threads, the lists
 * can be refreshed in the background; the read lock prevents the old handle
 * from being freed (use-after-free) while a query is running.
 */
class AdblockEngine private constructor(@Volatile private var handle: Long) {

    private val lock = ReentrantReadWriteLock()

    fun isValid(): Boolean = lock.read { handle != 0L }

    /**
     * @return [NativeAdblock] bit mask; 0 if there is no engine.
     */
    fun match(url: String, sourceUrl: String, requestType: String, method: String): Int = lock.read {
        val h = handle
        if (h == 0L) 0 else NativeAdblock.nativeMatch(h, url, sourceUrl, requestType, method)
    }

    /** An `$important` rule overrides exceptions (the engine's `should_block` logic). */
    fun blocks(url: String, sourceUrl: String, requestType: String, method: String = "GET"): Boolean {
        val r = match(url, sourceUrl, requestType, method)
        if (r and NativeAdblock.IMPORTANT != 0) return true
        return r and NativeAdblock.MATCHED != 0 && r and NativeAdblock.EXCEPTION == 0
    }

    /**
     * Decision for a request: [VERDICT_ALLOW], [VERDICT_BLOCK], or [VERDICT_REDIRECT] when
     * a `$redirect` rule matched and a stub resource should be served instead of an error
     * (the page then keeps working: `noop.js`, 1x1 gif, ...). An `$important` rule
     * overrides exceptions.
     */
    fun verdict(url: String, sourceUrl: String, requestType: String, method: String = "GET"): Int {
        val r = match(url, sourceUrl, requestType, method)
        val blocked = r and NativeAdblock.IMPORTANT != 0 ||
            (r and NativeAdblock.MATCHED != 0 && r and NativeAdblock.EXCEPTION == 0)
        return when {
            !blocked -> VERDICT_ALLOW
            r and NativeAdblock.REDIRECT != 0 -> VERDICT_REDIRECT
            else -> VERDICT_BLOCK
        }
    }

    /** Redirect resource (`data:` URL), `$removeparam` result and `$csp` directives; empty = none. */
    fun detail(url: String, sourceUrl: String, requestType: String, method: String = "GET"): NetworkDetail? =
        lock.read {
            val h = handle
            if (h == 0L) return@read null
            // An old prebuilt libadblock_jni.so has no such symbol: no redirects, plain blocking.
            val a = try {
                NativeAdblock.nativeNetworkDetail(h, url, sourceUrl, requestType, method)
            } catch (_: UnsatisfiedLinkError) {
                null
            } ?: return@read null
            NetworkDetail(
                redirect = a.getOrElse(0) { "" },
                rewrittenUrl = a.getOrElse(1) { "" },
                csp = a.getOrElse(2) { "" }
            )
        }

    fun cosmetic(url: String): CosmeticResult? = lock.read {
        val h = handle
        if (h == 0L) return@read null
        val a = NativeAdblock.nativeCosmetic(h, url) ?: return@read null
        CosmeticResult(
            css = a.getOrElse(NativeAdblock.COS_CSS) { "" },
            script = a.getOrElse(NativeAdblock.COS_SCRIPT) { "" },
            proceduralJson = a.getOrElse(NativeAdblock.COS_PROCEDURAL) { "[]" },
            genericHide = a.getOrElse(NativeAdblock.COS_GENERICHIDE) { "0" } == "1"
        )
    }

    /** Generic selectors matching the classes/ids actually present in the DOM. */
    fun classIdCss(
        classes: Array<String>,
        ids: Array<String>,
        exceptions: Array<String>
    ): String = lock.read {
        val h = handle
        if (h == 0L) return@read ""
        NativeAdblock.nativeClassIdCss(h, classes, ids, exceptions)?.firstOrNull() ?: ""
    }

    /** Serializes the engine straight to a file; the byte array never enters the Java heap. */
    fun serializeTo(file: java.io.File): Boolean = lock.read {
        val h = handle
        h != 0L && NativeAdblock.nativeSerializeToFile(h, file.absolutePath)
    }

    /**
     * Puts the newly built engine into service and frees the old one.
     *
     * Takes over the [other] handle; [other] is invalid after the call. For this
     * reason, operations such as [serializeTo] must be done before the swap.
     */
    fun swap(other: AdblockEngine) {
        val incoming = other.detach()
        if (incoming == 0L) return
        lock.write {
            val old = handle
            handle = incoming
            if (old != 0L) NativeAdblock.nativeFree(old)
        }
    }

    private fun detach(): Long = lock.write {
        val h = handle
        handle = 0L
        h
    }

    fun close() {
        lock.write {
            if (handle != 0L) {
                NativeAdblock.nativeFree(handle)
                handle = 0L
            }
        }
    }

    /** Loads a uBlock Origin scriptlet bundle given as JSON; call once while installing the engine. */
    fun loadResources(json: String): Boolean = lock.write {
        val h = handle
        h != 0L && NativeAdblock.nativeLoadResources(h, json)
    }

    /** Loads the bundled uBlock Origin scriptlets and redirect stubs; call once while installing the engine. */
    fun loadBundledResources(): Boolean = lock.write {
        val h = handle
        // An old prebuilt libadblock_jni.so has no such symbol: keep working without scriptlets.
        h != 0L && try {
            NativeAdblock.nativeLoadBundledResources(h)
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    data class NetworkDetail(val redirect: String, val rewrittenUrl: String, val csp: String)

    data class CosmeticResult(
        val css: String,
        val script: String,
        val proceduralJson: String,
        val genericHide: Boolean
    )

    companion object {
        const val VERDICT_ALLOW = 0
        const val VERDICT_BLOCK = 1
        const val VERDICT_REDIRECT = 2

        /** Engine-less instance (allows everything). */
        fun empty() = AdblockEngine(0L)

        fun fromFiles(paths: Array<String>, extra: String): AdblockEngine? {
            if (!NativeAdblock.available) return null
            val h = NativeAdblock.nativeNewFromFiles(paths, extra, true)
            return if (h == 0L) null else AdblockEngine(h)
        }

        fun fromCacheFile(file: java.io.File): AdblockEngine? {
            if (!NativeAdblock.available) return null
            val h = NativeAdblock.nativeFromCacheFile(file.absolutePath)
            return if (h == 0L) null else AdblockEngine(h)
        }
    }
}
