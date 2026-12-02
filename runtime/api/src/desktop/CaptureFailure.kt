package com.mindtravel.reduction.runtime.desktop

class CaptureFailure(val code: String, val status: Int = 409) : IllegalArgumentException(code)
