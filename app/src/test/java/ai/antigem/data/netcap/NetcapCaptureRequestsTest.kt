package ai.antigem.data.netcap

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class NetcapCaptureRequestsTest {
    @Test fun cancelBeforeServiceAttaches() = runBlocking {
        val requests = NetcapCaptureRequests()
        val request = NetcapCaptureRequests.Request()
        requests.replace(request)
        val reason = IllegalStateException("stopped")
        requests.cancel(request, reason)

        assertNull(requests.attach(request.id) { error("cancelled request must not attach") })
        assertSame(reason, request.result.await().exceptionOrNull())
    }

    @Test fun oldStopAndDestroyCannotCancelReplacement() = runBlocking {
        val requests = NetcapCaptureRequests()
        val first = NetcapCaptureRequests.Request()
        val second = NetcapCaptureRequests.Request()
        var stops = 0
        requests.replace(first)
        assertSame(first, requests.attach(first.id) { error("stale request must not stop the service") })
        requests.replace(second)
        assertSame(second, requests.attach(second.id) { stops++ })

        requests.cancel(first, IllegalStateException("revoked"))
        requests.cancel(first, IllegalStateException("destroyed"), stopService = false)
        assertTrue(first.result.await().isFailure)
        assertFalse(second.result.isCompleted)
        assertEquals(0, stops)

        requests.cancel(second, IllegalStateException("stopped"))
        requests.cancel(second, IllegalStateException("stopped again"))
        assertTrue(second.result.await().isFailure)
        assertEquals(1, stops)
    }
}
