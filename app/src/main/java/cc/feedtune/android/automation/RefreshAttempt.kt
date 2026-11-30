package cc.feedtune.android.automation

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class RefreshAttempt<T>(val succeeded: Boolean, val committed: T)

/**
 * A handled refresh error may occur after Room committed. Reconcile the committed inventory even
 * on failure, closing this attempt before a later manual import/pagination becomes the new baseline.
 * Cancellation or a failed read/checkpoint leaves the durable refreshing flag intact for recovery.
 */
internal suspend fun <T> refreshAndCheckpoint(
    refresh: suspend () -> Unit,
    checkpoint: suspend () -> T,
): RefreshAttempt<T> {
    val succeeded = try {
        refresh()
        true
    } catch (_: TimeoutCancellationException) {
        currentCoroutineContext().ensureActive()
        false
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        false
    }
    return RefreshAttempt(succeeded, checkpoint())
}
