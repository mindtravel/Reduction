package com.mindtravel.reduction.platform.android.ui.overlay

import android.content.Context
import android.util.TypedValue
import android.widget.EditText

internal fun overlayTextField(context: Context) = EditText(context).apply {
    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
}
