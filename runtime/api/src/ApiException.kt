package com.mindtravel.reduction.runtime.api

open class ApiException(message: String, cause: Throwable? = null) : Exception(message, cause)

class HttpStatusException(val status: Int, message: String) : ApiException(message)

/** The request never got an answer: no connection, a timeout, or a server too busy to reply. Worth trying again. */
class NetworkException(message: String, cause: Throwable? = null) : ApiException(message, cause)
