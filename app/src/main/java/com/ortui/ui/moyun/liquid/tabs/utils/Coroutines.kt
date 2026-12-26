// Adapted from SideKey / Kyant Backdrop for ShizukuNext; modified namespace and compatibility.
package com.ortui.ui.moyun.liquid.tabs.utils

suspend fun awaitFrame() {
    kotlinx.coroutines.android.awaitFrame()
}
