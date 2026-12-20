package io.vocaguard.data

import java.util.concurrent.atomic.AtomicLong

private val idCounter = AtomicLong(System.currentTimeMillis())

/** DECLINED = the user pressed Decline (saved to History, no missed-call notification). */
enum class CallDirection { INCOMING, OUTGOING, MISSED, DECLINED }

data class CallTranscript(
    val id: Long = idCounter.incrementAndGet(),
    val timestamp: Long = System.currentTimeMillis(),
    val text: String,
    val detectedScamTypes: List<String> = emptyList(),
    val phoneNumber: String = "",
    val isFalsePositive: Boolean = false,
    val direction: CallDirection = CallDirection.INCOMING
)
