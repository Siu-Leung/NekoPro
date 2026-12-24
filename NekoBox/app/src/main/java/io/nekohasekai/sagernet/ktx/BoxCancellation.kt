package io.nekohasekai.sagernet.ktx

import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import libcore.BoxInstance

/** Binds an owned temporary [box] to cancellation; callers dispose the hook and close the box. */
@OptIn(InternalCoroutinesApi::class)
internal suspend fun cancelPendingBoxOperationsOnCancellation(box: BoxInstance): DisposableHandle =
    currentCoroutineContext().job.invokeOnCompletion(onCancelling = true, invokeImmediately = true) { cause ->
        // Native cancellation only signals a context; blocking Close is reserved for the owning worker.
        if (cause != null) box.cancelPendingOperations()
    }
