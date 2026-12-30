package com.orbit.browser.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import java.io.File
import java.io.FileOutputStream

/** The picture behind the home page: kept as one downscaled JPEG in the app's own storage. */
object WallpaperStore {
    private const val MAX_SIDE = 1920

    fun file(context: Context) = File(context.filesDir, "home_wallpaper.jpg")

    fun exists(context: Context) = file(context).isFile

    fun clear(context: Context) {
        file(context).delete()
    }

    /** Copies, rotates (EXIF) and downsizes the chosen image. Blocks: run it off the UI thread. */
    fun save(context: Context, uri: Uri): Boolean = try {
        val resolver = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            false
        } else {
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= MAX_SIDE) sample *= 2
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            var bmp = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
            val rotation = resolver.openInputStream(uri)?.use {
                when (ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                    else -> 0f
                }
            } ?: 0f
            if (bmp == null) {
                false
            } else {
                val longest = maxOf(bmp.width, bmp.height)
                if (rotation != 0f || longest > MAX_SIDE) {
                    val scale = if (longest > MAX_SIDE) MAX_SIDE.toFloat() / longest else 1f
                    val m = Matrix().apply {
                        postRotate(rotation)
                        postScale(scale, scale)
                    }
                    val scaled = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
                    if (scaled !== bmp) bmp.recycle()
                    bmp = scaled
                }
                val tmp = File(context.filesDir, "home_wallpaper.tmp")
                FileOutputStream(tmp).use { bmp.compress(Bitmap.CompressFormat.JPEG, 88, it) }
                bmp.recycle()
                tmp.renameTo(file(context))
            }
        }
    } catch (_: Throwable) {
        false
    }

    /** The picture sized for a screen of [w] x [h] pixels (never larger than needed). */
    fun decode(file: File, w: Int, h: Int): Bitmap? = try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= w && bounds.outHeight / (sample * 2) >= h) sample *= 2
        BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })
    } catch (_: Throwable) {
        null
    }
}
