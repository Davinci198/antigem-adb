package ai.antigem.data.netcap

import kotlinx.coroutines.CompletableDeferred
import java.util.UUID

/** Mutated on the main thread. Readers on other threads can capture the current request before posting a stop. */
internal class NetcapCaptureRequests {
    class Request {
        val id: String = UUID.randomUUID().toString()
        val result = CompletableDeferred<Result<Unit>>()
        internal var onStop: (() -> Unit)? = null
    }

    @Volatile var current: Request? = null
        private set

    fun replace(request: Request) {
        val previous = current
        current = request
        previous?.onStop = null
        previous?.result?.complete(Result.failure(IllegalStateException("replaced by a new capture")))
    }

    /** Called after the Android service has promoted itself, including for requests already cancelled. */
    fun attach(id: String?, onStop: () -> Unit): Request? = current?.takeIf { it.id == id }?.also {
        it.onStop = onStop
    }

    fun cancel(request: Request, error: Throwable, stopService: Boolean = true) {
        if (current !== request) return
        current = null
        val onStop = request.onStop
        request.onStop = null
        request.result.complete(Result.failure(error))
        if (stopService) onStop?.invoke()
    }
}
