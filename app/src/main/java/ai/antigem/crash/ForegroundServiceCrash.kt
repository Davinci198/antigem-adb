package ai.antigem.crash

internal object ForegroundServiceCrash {
    const val EXCEPTION = "ForegroundServiceDidNotStartInTimeException"
    private const val START_FAILED = "Context.startForegroundService() did not then call Service.startForeground()"
    private val component = Regex("""ServiceRecord\{\S+ u\d+ [\w.]+/([\w.$]+)(?=[\s}])""")

    fun summary(errorLine: String): String? {
        if (START_FAILED !in errorLine) return null
        val service = component.find(errorLine)?.groupValues?.get(1)?.substringAfterLast('.')
        val exception = if (errorLine.startsWith("android.app.RemoteServiceException:")) {
            "RemoteServiceException"
        } else {
            EXCEPTION
        }
        return if (service.isNullOrBlank()) errorLine else "$service\n$exception"
    }
}
