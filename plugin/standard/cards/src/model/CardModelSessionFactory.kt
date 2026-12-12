package com.mindtravel.reduction.plugin.standard.cards.model

import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.api.model.ModelSession

fun interface CardModelSessionFactory {
    fun open(settings: AppSettings): ModelSession
}
