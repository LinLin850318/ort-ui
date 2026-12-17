// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.data

import com.ortui.model.DeviceProfile

/** 单个字段的比对结果。 */
data class FieldCheck(
    val field: String,
    val expected: String,
    val actual: String,
    val status: Status
) {
    enum class Status { HIT, MISSING, MISMATCH, WILDCARD }

    val label: String = when (field) {
            "vendor" -> "厂商"
            "brand" -> "品牌"
            "series" -> "系列"
            "model" -> "型号"
            "codename" -> "代号"
            "os" -> "系统"
            "os_version" -> "系统版本"
            "android_api" -> "Android API"
            "soc" -> "芯片"
            "fingerprint" -> "指纹"
            "image_keywords" -> "镜像关键字"
            else -> field
        }
}

data class ProfileMatch(
    val profile: DeviceProfile,
    val checks: List<FieldCheck>
) {
    val hits: List<FieldCheck> get() = checks.filter { it.status == FieldCheck.Status.HIT }
    val missing: List<FieldCheck> get() = checks.filter { it.status == FieldCheck.Status.MISSING }
    val mismatches: List<FieldCheck> get() = checks.filter { it.status == FieldCheck.Status.MISMATCH }
    val matched: Boolean get() = mismatches.isEmpty() && hits.isNotEmpty()
    val score: Int get() = hits.size * 10 - missing.size

    val summary: String
        get() = buildString {
            append(if (matched) "匹配到 ${profile.title}" else "未匹配到机型")
            if (profile.os.isNotBlank()) append("（${profile.os}${if (profile.osVersion.isNotBlank() && profile.osVersion != "*") " ${profile.osVersion}" else ""}）")
            if (hits.isNotEmpty()) append("\n命中：").append(hits.joinToString("、") { "${it.label}=${it.actual.ifBlank { it.expected }}" })
            if (missing.isNotEmpty()) append("\n缺失：").append(missing.joinToString("、") { it.label })
            if (mismatches.isNotEmpty()) append("\n不符：").append(mismatches.joinToString("、") { "${it.label}（期望 ${it.expected}，实际 ${it.actual}）" })
        }
}

/**
 * 把配置规则与从安装包 / 手动输入中提取的事实做比对。
 *
 * - 大小写不敏感、忽略首尾空格；
 * - `*` 为通配符；
 * - 字段缺失记为 MISSING，不影响其它字段；
 * - 任一非通配字段不符则整条机型不匹配。
 */
object ProfileMatcher {

    val FIELDS = listOf(
        "vendor", "brand", "series", "model", "codename", "os", "os_version",
        "android_api", "soc", "fingerprint"
    )

    fun wildcardMatch(pattern: String, value: String): Boolean {
        val p = pattern.trim()
        val v = value.trim()
        if (p.isEmpty()) return true
        if (v.isEmpty()) return false
        val regex = buildString {
            append('^')
            p.split('*').forEachIndexed { i, part ->
                if (i > 0) append(".*")
                append(java.util.regex.Pattern.quote(part))
            }
            append('$')
        }
        return runCatching { Regex(regex, RegexOption.IGNORE_CASE).matches(v) }.getOrDefault(false)
    }

    fun matchOne(
        profile: DeviceProfile,
        facts: Map<String, String>,
        fileNames: List<String> = emptyList()
    ): ProfileMatch {
        val checks = mutableListOf<FieldCheck>()
        FIELDS.forEach { field ->
            val expected = when (field) {
                "vendor" -> profile.vendor
                "brand" -> profile.brand
                "series" -> profile.series
                "model" -> profile.model
                "codename" -> profile.codename
                "os" -> profile.os
                "os_version" -> profile.osVersion
                "android_api" -> profile.androidApi
                "soc" -> profile.soc
                "fingerprint" -> profile.fingerprint
                else -> ""
            }.trim()
            val actual = facts[field].orEmpty().trim()
            when {
                expected.isEmpty() || expected == "*" -> checks += FieldCheck(field, expected, actual, FieldCheck.Status.WILDCARD)
                actual.isEmpty() -> checks += FieldCheck(field, expected, actual, FieldCheck.Status.MISSING)
                field == "fingerprint" -> {
                    val anyFingerprint = actual.split('\n').any { wildcardMatch(expected, it) }
                    checks += FieldCheck(field, expected, actual.lineSequence().first(), if (anyFingerprint) FieldCheck.Status.HIT else FieldCheck.Status.MISMATCH)
                }
                actual.contains('\n') && actual.lineSequence().any { wildcardMatch(expected, it) } ->
                    checks += FieldCheck(field, expected, actual.lineSequence().first(), FieldCheck.Status.HIT)
                wildcardMatch(expected, actual) -> checks += FieldCheck(field, expected, actual, FieldCheck.Status.HIT)
                else -> checks += FieldCheck(field, expected, actual, FieldCheck.Status.MISMATCH)
            }
        }

        if (profile.imageKeywords.isNotEmpty()) {
            val joined = fileNames.joinToString(" ")
            val hitKeyword = profile.imageKeywords.firstOrNull { keywordHits(it, fileNames) }
            when {
                fileNames.isEmpty() -> checks += FieldCheck("image_keywords", profile.imageKeywords.joinToString(","), "", FieldCheck.Status.MISSING)
                hitKeyword != null -> checks += FieldCheck("image_keywords", profile.imageKeywords.joinToString(","), hitKeyword, FieldCheck.Status.HIT)
                else -> checks += FieldCheck("image_keywords", profile.imageKeywords.joinToString(","), joined.take(120), FieldCheck.Status.MISSING)
            }
        }
        return ProfileMatch(profile, checks)
    }

    fun match(
        profiles: List<DeviceProfile>,
        facts: Map<String, String>,
        fileNames: List<String> = emptyList()
    ): ProfileMatch? = profiles
        .map { matchOne(it, facts, fileNames) }
        .filter { it.matched }
        .maxByOrNull { it.score }

    private fun keywordHits(keyword: String, fileNames: List<String>): Boolean {
        if (keyword.isBlank()) return false
        return fileNames.any { name ->
            if (keyword.contains('*')) wildcardMatch(keyword, name)
            else name.contains(keyword, ignoreCase = true)
        }
    }
}
