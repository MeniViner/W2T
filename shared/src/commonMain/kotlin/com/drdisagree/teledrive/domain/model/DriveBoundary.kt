package com.drdisagree.teledrive.domain.model

object DriveBoundary {
    val transportEnabled = false
    fun requireTransport() = check(transportEnabled) { "W2T is offline" }
    fun marked(description: String) = description == "#w2t-v1-storage"
}
