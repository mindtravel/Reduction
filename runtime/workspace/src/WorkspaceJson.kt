package com.mindtravel.reduction.runtime.workspace

import org.json.JSONArray

fun JSONArray.objects() = (0 until length()).map(::getJSONObject)
