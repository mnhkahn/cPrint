package com.nokoprint.core

/**
 * JNI shim for our own compiled brlaser build (libdrvbrlaserJNI.so).
 * The native exports live under the shared com.nokoprint.core.DrvWrapper_<name>
 * convention so the existing NativeDriver loader can bind it.
 */
class DrvWrapper_brlaser : NativeDrv {
    external override fun doExec(argv: Array<String>, env: Array<String>, libDir: String, outFds: IntArray): Long
    external override fun doWait(handle: Long): Int
    external override fun doDestroy(handle: Long)
}
