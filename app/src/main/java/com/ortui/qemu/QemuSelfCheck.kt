// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.qemu

import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Runs [QemuRuntime.selfCheck] once per app start on a background thread and
 * publishes the result. The UI observes [report]; a missing or incompatible
 * QEMU only produces an error report, never a crash.
 */
object QemuSelfCheck {

    private const val TAG = "QemuSelfCheck"

    private val _report = MutableStateFlow<QemuRuntime.Report?>(null)
    val report: StateFlow<QemuRuntime.Report?> = _report.asStateFlow()

    @Volatile
    private var started = false

    fun start(context: Context) {
        if (started) return
        started = true
        val app = context.applicationContext
        Thread({
            val result = try {
                QemuRuntime.selfCheck(app)
            } catch (t: Throwable) {
                QemuRuntime.failure(app, t)
            }
            _report.value = result
            Log.i(TAG, result.detail)
        }, "qemu-selfcheck").apply { isDaemon = true }.start()
    }
}
