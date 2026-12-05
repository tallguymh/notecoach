@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package com.notecoach.shared.net

import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.suspendCancellableCoroutine
import platform.Foundation.HTTPBody
import platform.Foundation.NSData
import platform.Foundation.NSString
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.NSURL
import platform.Foundation.NSMutableURLRequest
import platform.Foundation.NSURLRequest
import platform.Foundation.NSURLSession
import platform.Foundation.NSURLSessionConfiguration
import platform.Foundation.create
import platform.Foundation.data
import platform.Foundation.dataTaskWithRequest
import platform.Foundation.dataWithBytes
import platform.Foundation.setHTTPMethod
import platform.Foundation.setValue
import platform.posix.memcpy
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private val sharedSession: NSURLSession by lazy {
    NSURLSession.sessionWithConfiguration(NSURLSessionConfiguration.defaultSessionConfiguration)
}

internal actual suspend fun httpGet(url: String, apiKey: String, sessionId: String?): String {
    val request = NSMutableURLRequest.requestWithURL(
        NSURL.URLWithString(url) ?: throw ApiException("Bad URL: $url", 0),
    )
    request.setHTTPMethod("GET")
    request.setValue(apiKey, forHTTPHeaderField = "X-API-Key")
    sessionId?.let { request.setValue(it, forHTTPHeaderField = "X-Session-Id") }
    request.setValue("application/json", forHTTPHeaderField = "Accept")
    return perform(request)
}

internal actual suspend fun httpGetBytes(url: String, apiKey: String, sessionId: String?): ByteArray {
    val request = NSMutableURLRequest.requestWithURL(
        NSURL.URLWithString(url) ?: throw ApiException("Bad URL: $url", 0),
    )
    request.setHTTPMethod("GET")
    request.setValue(apiKey, forHTTPHeaderField = "X-API-Key")
    sessionId?.let { request.setValue(it, forHTTPHeaderField = "X-Session-Id") }
    return performBytes(request)
}

internal actual suspend fun httpPostMultipart(
    url: String,
    apiKey: String,
    sessionId: String?,
    contentType: String,
    body: ByteArray,
): String {
    val request = baseRequest(url, apiKey, contentType, sessionId)
    request.setHTTPMethod("POST")
    request.HTTPBody = body.toNSData()
    return perform(request)
}

internal actual suspend fun httpPutMultipart(
    url: String,
    apiKey: String,
    sessionId: String?,
    contentType: String,
    body: ByteArray,
): String {
    val request = baseRequest(url, apiKey, contentType, sessionId)
    request.setHTTPMethod("PUT")
    request.HTTPBody = body.toNSData()
    return perform(request)
}

internal actual suspend fun httpDelete(url: String, apiKey: String, sessionId: String?): String {
    val request = NSMutableURLRequest.requestWithURL(
        NSURL.URLWithString(url) ?: throw ApiException("Bad URL: $url", 0),
    )
    request.setHTTPMethod("DELETE")
    request.setValue(apiKey, forHTTPHeaderField = "X-API-Key")
    sessionId?.let { request.setValue(it, forHTTPHeaderField = "X-Session-Id") }
    return perform(request)
}

private fun baseRequest(url: String, apiKey: String, contentType: String, sessionId: String? = null): NSMutableURLRequest {
    val request = NSMutableURLRequest.requestWithURL(
        NSURL.URLWithString(url) ?: throw ApiException("Bad URL: $url", 0),
    )
    request.setValue(apiKey, forHTTPHeaderField = "X-API-Key")
    sessionId?.let { request.setValue(it, forHTTPHeaderField = "X-Session-Id") }
    request.setValue(contentType, forHTTPHeaderField = "Content-Type")
    request.setValue("application/json", forHTTPHeaderField = "Accept")
    return request
}

internal actual suspend fun httpPostJson(url: String, apiKey: String, body: String): String {
    val request = baseRequest(url, apiKey, "application/json")
    request.setHTTPMethod("POST")
    request.HTTPBody = body.encodeToByteArray().toNSData()
    return perform(request)
}

private suspend fun perform(request: NSURLRequest): String =
    performBytes(request).decodeToString()

private suspend fun performBytes(request: NSURLRequest): ByteArray =
    suspendCancellableCoroutine { cont ->
        val task = sharedSession.dataTaskWithRequest(request) { data, response, error ->
            if (error != null) {
                cont.resumeWithException(
                    ApiException(error.localizedDescription ?: "transport error", -1),
                )
            } else {
                val code = (response as? platform.Foundation.NSHTTPURLResponse)?.statusCode?.toInt() ?: 200
                val bytes = data?.toByteArray() ?: ByteArray(0)
                if (code !in 200..299) {
                    cont.resumeWithException(
                        ApiException("HTTP $code: ${bytes.decodeToString()}", code),
                    )
                } else {
                    cont.resume(bytes)
                }
            }
        }
        task.resume()
        cont.invokeOnCancellation { task.cancel() }
    }

private fun ByteArray.toNSData(): NSData {
    if (isEmpty()) return NSData.data()
    return usePinned { pinned ->
        NSData.dataWithBytes(pinned.addressOf(0), size.toULong()) ?: NSData.data()
    }
}

private fun NSData.toByteArray(): ByteArray {
    val size = length.toInt()
    val out = ByteArray(size)
    if (size > 0) {
        out.usePinned { pinned ->
            memcpy(pinned.addressOf(0), bytes, size.toULong())
        }
    }
    return out
}

private fun ByteArray.decodeToString(): String {
    var result: String? = null
    if (isNotEmpty()) {
        usePinned { pinned ->
            result = NSString.create(pinned.addressOf(0), length = size.toULong(), encoding = NSUTF8StringEncoding)?.toString()
        }
    }
    return result ?: ""
}