package com.orbit.browser.ui

import android.view.View
import android.view.ViewGroup

/**
 * Leaves screen-off to the system. WebView sets keepScreenOn on a child view
 * while video plays, so that flag is cleared after each layout.
 */
object ScreenTimeout {

    fun follow(root: View) {
        root.viewTreeObserver.addOnGlobalLayoutListener { clear(root) }
    }

    private fun clear(view: View) {
        if (view.keepScreenOn) view.keepScreenOn = false
        if (view is ViewGroup) for (i in 0 until view.childCount) clear(view.getChildAt(i))
    }
}
