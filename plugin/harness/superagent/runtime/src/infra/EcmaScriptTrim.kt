package com.mindtravel.reduction.plugin.harness.superagent.runtime.infra

internal const val JS_SPACE = "[\\u0009-\\u000D\\u0020\\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000\\uFEFF]"
private val JS_TRIM = Regex("^$JS_SPACE+|$JS_SPACE+$")

internal fun jsTrim(value: String): String = JS_TRIM.replace(value, "")
