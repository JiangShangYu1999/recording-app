package com.example.recordingmvp

internal enum class AiJobStatus {
    QUEUED, WAITING_RESOURCE, PROCESSING, SUCCEEDED, FAILED, CANCELLED
}

internal object AiJobRules {
    const val DEFAULT_MAX_ATTEMPTS = 3
    private const val BASE_DELAY_MS = 30_000L
    private const val MAX_DELAY_MS = 900_000L

    val activeStatuses = listOf(AiJobStatus.QUEUED, AiJobStatus.WAITING_RESOURCE, AiJobStatus.PROCESSING)

    fun canTransition(from: AiJobStatus, to: AiJobStatus, attempts: Int, maxAttempts: Int): Boolean =
        when (from) {
            AiJobStatus.QUEUED -> when (to) {
                AiJobStatus.WAITING_RESOURCE, AiJobStatus.CANCELLED -> true
                AiJobStatus.PROCESSING -> attempts < maxAttempts
                else -> false
            }
            AiJobStatus.WAITING_RESOURCE -> when (to) {
                AiJobStatus.QUEUED, AiJobStatus.CANCELLED -> true
                AiJobStatus.PROCESSING -> attempts < maxAttempts
                else -> false
            }
            AiJobStatus.PROCESSING ->
                to == AiJobStatus.SUCCEEDED || to == AiJobStatus.FAILED || to == AiJobStatus.CANCELLED
            AiJobStatus.FAILED -> to == AiJobStatus.QUEUED && attempts < maxAttempts
            AiJobStatus.SUCCEEDED, AiJobStatus.CANCELLED -> false
        }

    fun retryAvailableAt(now: Long, attempts: Int, maxAttempts: Int, retryable: Boolean): Long? {
        if (!retryable || !canTransition(AiJobStatus.FAILED, AiJobStatus.QUEUED, attempts, maxAttempts)) return null
        require(attempts > 0)
        val delay = (BASE_DELAY_MS shl (attempts - 1).coerceAtMost(5)).coerceAtMost(MAX_DELAY_MS)
        return now.coerceAtMost(Long.MAX_VALUE - delay) + delay
    }
}
