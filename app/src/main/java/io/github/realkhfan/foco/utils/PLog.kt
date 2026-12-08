package io.github.realkhfan.foco.utils

import android.util.Log

/** Small logging adapter used by the imported MGC EIS diagnostics. */
object PLog {
    fun d(tag: String, message: String) { Log.d(tag, message) }
    fun i(tag: String, message: String) { Log.i(tag, message) }
    fun w(tag: String, message: String) { Log.w(tag, message) }
    fun w(tag: String, message: String, error: Throwable) { Log.w(tag, message, error) }
    fun e(tag: String, message: String) { Log.e(tag, message) }
    fun e(tag: String, message: String, error: Throwable) { Log.e(tag, message, error) }
}
