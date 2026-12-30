package com.orbit.browser.ui

import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.orbit.browser.R
import com.orbit.browser.script.UserScript
import com.orbit.browser.script.UserScripts

/** Download, confirm and install a userscript. */
object UserScriptInstaller {

    /** [onClose] runs when the dialog ends, whether the script was installed or not. */
    fun installFromUrl(activity: AppCompatActivity, url: String, onClose: () -> Unit = {}) {
        val manager = UserScripts.get(activity)
        Toast.makeText(activity, R.string.us_fetching, Toast.LENGTH_SHORT).show()
        manager.pool.execute {
            val source = try {
                manager.fetchSource(url)
            } catch (_: Exception) {
                null
            }
            activity.runOnUiThread {
                if (activity.isFinishing) return@runOnUiThread
                if (source == null) {
                    Toast.makeText(activity, R.string.us_fetch_failed, Toast.LENGTH_LONG).show()
                    onClose()
                } else {
                    offer(activity, source, url, onClose)
                }
            }
        }
    }

    fun offer(activity: AppCompatActivity, source: String, sourceUrl: String?, onClose: () -> Unit = {}) {
        val manager = UserScripts.get(activity)
        val script = UserScript.parse(source, sourceUrl)
        if (script == null) {
            Toast.makeText(activity, R.string.us_invalid, Toast.LENGTH_LONG).show()
            onClose()
            return
        }
        val existing = manager.store.get(script.id)
        val runs = (script.matches + script.includes).ifEmpty { listOf("*") }.take(6).joinToString("\n")
        val msg = StringBuilder()
        msg.append(script.name)
        if (script.version.isNotEmpty()) msg.append(" ").append(script.version)
        if (script.description.isNotEmpty()) msg.append("\n").append(script.description)
        msg.append("\n\n").append(activity.getString(R.string.us_runs_on)).append("\n").append(runs)
        if (script.allows("xmlhttpRequest")) msg.append("\n\n").append(activity.getString(R.string.us_warn_network))
        AlertDialog.Builder(activity)
            .setTitle(if (existing != null) R.string.us_update_title else R.string.us_install_title)
            .setMessage(msg)
            .setPositiveButton(if (existing != null) R.string.us_update else R.string.us_install) { _, _ ->
                manager.pool.execute {
                    val failed = manager.install(script, source)
                    activity.runOnUiThread {
                        val text = if (failed == null) {
                            activity.getString(
                                if (existing != null) R.string.us_updated else R.string.us_installed, script.name
                            )
                        } else activity.getString(R.string.us_dep_failed, failed)
                        Toast.makeText(activity, text, Toast.LENGTH_LONG).show()
                        onClose()
                    }
                }
            }
            .setNegativeButton(R.string.cancel) { _, _ -> onClose() }
            .setOnCancelListener { onClose() }
            .show()
    }
}
