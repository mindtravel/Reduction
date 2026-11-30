package com.mindtravel.reduction.feature.cards.model

import com.mindtravel.reduction.core.settings.AppSettings
import com.mindtravel.reduction.model.chat.ModelSession

fun interface CardModelSessionFactory {
    fun open(settings: AppSettings): ModelSession
}
