package com.notecoach.app

import kotlin.coroutines.cancellation.CancellationException

/**
 * Like [runCatching], but rethrows [CancellationException].
 *
 * A coroutine launched from a composable is cancelled with
 * `LeftCompositionCancellationException` ("The coroutine scope left the
 * composition") whenever that effect leaves composition or its keys change.
 * That exception is an `IllegalStateException`, so a plain `runCatching`
 * swallows it, turns it into `Result.failure`, and the UI then reports our own
 * teardown as a user-facing error. Every suspend call whose failure is shown
 * to the user should go through this instead.
 */
inline fun <T> attempt(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    Result.failure(e)
}
