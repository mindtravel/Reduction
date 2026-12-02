package com.mindtravel.reduction.core.tool

import com.mindtravel.reduction.runtime.materials.CardLifecycleReceipt
import org.json.JSONObject

fun CardLifecycleReceipt.proof(sourcePath: String): JSONObject =
    toJson().put("action","card." + action).put("source",sourcePath)
