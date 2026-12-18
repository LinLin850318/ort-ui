// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.vm

import android.content.Context
import com.ortui.model.SystemImage
import java.io.File

/** 把镜像条目解析成实际文件，供引擎路由判断客机形态。 */
object EngineRouterGuest {
    fun of(@Suppress("UNUSED_PARAMETER") context: Context, image: SystemImage): File? {
        val candidates = buildList {
            if (image.bootDisk.isNotBlank()) add(image.bootDisk)
            addAll(image.files)
        }
        return candidates.asSequence()
            .map { if (it.startsWith("/")) File(it) else File(image.dir, it) }
            .firstOrNull { it.isFile }
    }
}
