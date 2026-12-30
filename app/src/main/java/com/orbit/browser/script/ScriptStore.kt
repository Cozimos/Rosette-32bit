package com.orbit.browser.script

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Userscripts on disk (`filesDir/userscripts`): `index.json` (headers), `<id>.js` (source),
 * `values.json` (GM_setValue data), `deps/` (cached @require / @resource files).
 */
class ScriptStore(context: Context) {

    private val dir = File(context.applicationContext.filesDir, "userscripts")
    private val indexFile = File(dir, "index.json")
    private val valuesFile = File(dir, "values.json")
    private val depDir = File(dir, "deps")

    @Volatile
    private var snapshot: List<UserScript>? = null
    private var values: JSONObject? = null
    private val flushPending = AtomicBoolean(false)
    private val io = Executors.newSingleThreadExecutor { r ->
        Thread(r, "userscripts-io").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }
    }

    /** Increases on every change; document-start scripts are re-registered when it moves. */
    @Volatile
    var revision = 0
        private set

    fun list(): List<UserScript> = snapshot ?: synchronized(this) {
        snapshot ?: readIndex().also { snapshot = it }
    }

    fun get(id: String): UserScript? = list().firstOrNull { it.id == id }

    fun source(id: String): String? = try {
        File(dir, "$id.js").takeIf { it.isFile }?.readText()
    } catch (_: Exception) {
        null
    }

    /** Adds or replaces a script; an existing script keeps its enabled state. */
    @Synchronized
    fun put(script: UserScript, source: String) {
        writeAtomic(File(dir, "${script.id}.js"), source.toByteArray(Charsets.UTF_8))
        val old = get(script.id)
        val next = script.copy(
            enabled = old?.enabled ?: script.enabled,
            installedAt = old?.installedAt ?: script.installedAt
        )
        commit(list().filter { it.id != script.id } + next)
    }

    @Synchronized
    fun setEnabled(id: String, enabled: Boolean) {
        commit(list().map { if (it.id == id) it.copy(enabled = enabled) else it })
    }

    @Synchronized
    fun remove(id: String) {
        File(dir, "$id.js").delete()
        valuesObj().remove(id)
        scheduleFlush()
        commit(list().filter { it.id != id })
    }

    private fun commit(next: List<UserScript>) {
        snapshot = next
        revision++
        val arr = JSONArray()
        next.forEach { arr.put(it.toJson()) }
        writeAtomic(indexFile, arr.toString().toByteArray(Charsets.UTF_8))
    }

    private fun readIndex(): List<UserScript> = try {
        val arr = JSONArray(indexFile.readText())
        (0 until arr.length()).mapNotNull { UserScript.fromJson(arr.getJSONObject(it)) }
    } catch (_: Exception) {
        emptyList()
    }

    // ---------------------------------------------------------------- dependencies

    fun readDep(url: String): String? = try {
        File(depDir, UserScript.md5(url)).takeIf { it.isFile }?.readText()
    } catch (_: Exception) {
        null
    }

    fun readDepBytes(url: String): ByteArray? = try {
        File(depDir, UserScript.md5(url)).takeIf { it.isFile }?.readBytes()
    } catch (_: Exception) {
        null
    }

    fun hasDep(url: String) = File(depDir, UserScript.md5(url)).isFile

    fun writeDep(url: String, bytes: ByteArray) {
        depDir.mkdirs()
        writeAtomic(File(depDir, UserScript.md5(url)), bytes)
    }

    // ---------------------------------------------------------------------- values

    @Synchronized
    private fun valuesObj(): JSONObject = values ?: (try {
        JSONObject(valuesFile.readText())
    } catch (_: Exception) {
        JSONObject()
    }).also { values = it }

    /** JSON text of the stored value, or "" if there is none. */
    @Synchronized
    fun getValue(id: String, name: String): String =
        valuesObj().optJSONObject(id)?.optString(name, "") ?: ""

    @Synchronized
    fun setValue(id: String, name: String, json: String) {
        if (json.length > MAX_VALUE) return
        val o = valuesObj()
        val s = o.optJSONObject(id) ?: JSONObject().also { o.put(id, it) }
        s.put(name, json)
        scheduleFlush()
    }

    @Synchronized
    fun deleteValue(id: String, name: String) {
        valuesObj().optJSONObject(id)?.remove(name)
        scheduleFlush()
    }

    @Synchronized
    fun listValues(id: String): String {
        val arr = JSONArray()
        valuesObj().optJSONObject(id)?.keys()?.forEach { arr.put(it) }
        return arr.toString()
    }

    private fun scheduleFlush() {
        if (!flushPending.compareAndSet(false, true)) return
        io.execute {
            try {
                Thread.sleep(400)
            } catch (_: InterruptedException) {
            }
            flushPending.set(false)
            val text = synchronized(this) { valuesObj().toString() }
            try {
                writeAtomic(valuesFile, text.toByteArray(Charsets.UTF_8))
            } catch (_: Exception) {
            }
        }
    }

    private fun writeAtomic(file: File, bytes: ByteArray) {
        file.parentFile?.mkdirs()
        val tmp = File(file.path + ".tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(file)) {
            file.writeBytes(bytes)
            tmp.delete()
        }
    }

    private companion object {
        const val MAX_VALUE = 1_000_000
    }
}
