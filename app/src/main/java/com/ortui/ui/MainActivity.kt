// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.ortui.OrtApp

/**
 * 唯一的 Activity。界面全部交给 [YouGuestApp]：
 * Material 3 的 Scaffold + NavigationBar，页面各自一个文件，互不共享状态。
 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            YouGuestApp(application as OrtApp)
        }
    }
}
