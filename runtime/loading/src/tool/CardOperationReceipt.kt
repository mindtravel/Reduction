package com.mindtravel.reduction.runtime.loading.tool

import com.mindtravel.reduction.runtime.api.materials.CardLifecycleReceipt
import org.json.JSONObject

fun CardLifecycleReceipt.proof(sourcePath: String): JSONObject =
    toJson().put("action","card." + action).put("source",sourcePath)
