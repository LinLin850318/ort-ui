// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from SideKey / Kyant Backdrop for ShizukuNext; modified namespace and compatibility.
package com.ortui.ui.liquid.tabs.utils

suspend fun awaitFrame() {
    kotlinx.coroutines.android.awaitFrame()
}
