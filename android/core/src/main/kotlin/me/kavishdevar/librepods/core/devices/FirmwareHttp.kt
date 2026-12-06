/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.devices

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.SocketTimeoutException
import javax.net.ssl.HttpsURLConnection

internal suspend fun <T> HttpsURLConnection.withFirmwareHttpDeadline(
    totalMillis: Long,
    operation: suspend HttpsURLConnection.() -> T,
): T = supervisorScope {
    val request = async(Dispatchers.IO, start = CoroutineStart.LAZY) { operation(this@withFirmwareHttpDeadline) }
    try {
        val result = withTimeoutOrNull(totalMillis) { Result.success(request.await()) }
            ?: throw SocketTimeoutException()
        result.getOrThrow()
    } finally {
        request.cancel()
        // A socket read can ignore coroutine cancellation while the peer keeps sending bytes.
        withContext(NonCancellable + Dispatchers.IO) { disconnect() }
    }
}
