package com.mindtravel.reduction.runtime.api.desktop

class CaptureFailure(val code: String, val status: Int = 409) : IllegalArgumentException(code)
