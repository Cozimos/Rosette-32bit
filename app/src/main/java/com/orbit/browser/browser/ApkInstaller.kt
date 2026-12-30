package com.orbit.browser.browser

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import com.orbit.browser.R

/** Hands a downloaded APK to the system installer, asking for "install unknown apps" first. */
object ApkInstaller {

    const val APK_MIME = "application/vnd.android.package-archive"

    fun isApk(mime: String?, name: String?): Boolean =
        mime == APK_MIME || name?.endsWith(".apk", ignoreCase = true) == true

    /** @return false if the user has to allow installs from Orbit first (settings opened). */
    fun install(activity: Activity, uri: Uri): Boolean {
        // Android 8+: the permission is per app and has to be granted in system settings.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !activity.packageManager.canRequestPackageInstalls()
        ) {
            Toast.makeText(activity, R.string.apk_allow_installs, Toast.LENGTH_LONG).show()
            try {
                activity.startActivity(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + activity.packageName))
                )
            } catch (_: ActivityNotFoundException) {
            }
            return false
        }
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, APK_MIME)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            activity.startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(activity, R.string.apk_no_installer, Toast.LENGTH_LONG).show()
            false
        }
    }
}
