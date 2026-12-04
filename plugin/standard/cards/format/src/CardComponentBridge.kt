package com.mindtravel.reduction.plugin.standard.cards.format

import org.json.JSONException
import org.json.JSONObject

/** Transforms only a supplied document or fragment. The editor owns authorization and commit. */
object CardComponentBridge {
    fun prepare(raw: String): String = try {
        val request = JSONObject(raw)
        when {
            request.has("attachment") -> {
                val attachment = CardAttachmentComponent(request.getJSONObject("attachment"))
                JSONObject().put("html", attachment.block().outerHtml()).put("wantsText", attachment.wantsText).toString()
            }
            request.has("media") -> {
                val media = request.getJSONObject("media")
                val html = CardComponents.mediaFragment(media.getString("id"), media.getString("type"), media.getString("alt"))
                JSONObject().put("html", html).toString()
            }
            else -> CardComponents.apply(request).toString()
        }
    } catch (error: CardTableProblem) {
        JSONObject().put("error",error.message).put("errorCode",error.code).toString()
    } catch (error: IllegalArgumentException) {
        JSONObject().put("error", error.message ?: "CARD 组件无效").toString()
    } catch (error: JSONException) {
        JSONObject().put("error", "CARD 组件请求无效").toString()
    }
}
