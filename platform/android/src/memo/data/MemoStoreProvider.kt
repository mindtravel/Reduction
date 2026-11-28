package com.mindtravel.reduction.feature.memo.data

import android.content.Context

object MemoStoreProvider {
    @Volatile
    var provider: ((Context) -> MemoStore?)? = null

    fun get(context: Context): MemoStore? = provider?.invoke(context)
}
