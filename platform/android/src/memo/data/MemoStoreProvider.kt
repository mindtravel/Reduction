package com.mindtravel.reduction.platform.android.memo.data

import com.mindtravel.reduction.plugin.standard.tasks.storage.MemoStore

import android.content.Context

object MemoStoreProvider {
    @Volatile
    var provider: ((Context) -> MemoStore?)? = null

    fun get(context: Context): MemoStore? = provider?.invoke(context)
}
