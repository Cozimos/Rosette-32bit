package com.orbit.browser.newpipe

import android.app.Application

/** Holds the application for code copied from NewPipe that needs a global context. */
object NewPipeEnv {
    lateinit var app: Application
}
