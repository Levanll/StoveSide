package cn.levanll.stoveside.update

/**
 * Bounded read-only observation after a single actual known-session abandon.
 * Does not authorize abandonment, retry, opening, or any other mutation.
 * Caller supplies exact immutable identity comparisons for present results.
 */
internal object OriginalSessionAbsence {
    enum class Observation { Absent, PresentExact, ChangedOrUnknown }
    const val MAX_OBSERVATIONS=101
    const val MAX_WAIT_MS=5000L
    private const val INTERVAL_MS=50L

    /**
     * Two consecutive null observations required. No present result after
     * first absence is accepted, even if it is the same known identity.
     * Without complete identity witness, no waiting on a present result.
     *
     * Timeout and count bound new observations and scheduled waits, not the
     * duration of an already blocked Binder call. Late read cannot pass.
     * Exceptions, cancellation and fatal errors propagate to existing
     * physical uncertainty handling; do not turn a throw into clean.
     */
    fun settle(allowPoll:Boolean,now:()->Long,wait:(Long)->Unit,
        observe:()->Observation):Boolean {
        val start=now()
        if(start<0 || start>Long.MAX_VALUE-MAX_WAIT_MS)return false
        val deadline=start+MAX_WAIT_MS
        var previous=start
        fun current():Long? {
            val t=now()
            if(t<previous || t>=deadline)return null
            previous=t
            return t
        }
        var count=0
        var seenAbsent=false
        while(count<MAX_OBSERVATIONS) {
            current()?:return false
            val value=observe()
            count++
            val after=current()?:return false
            if(seenAbsent)return value==Observation.Absent
            when(value) {
                Observation.Absent->seenAbsent=true // immediate second read, not delayed
                Observation.ChangedOrUnknown->return false
                Observation.PresentExact->{
                    if(!allowPoll || count>=MAX_OBSERVATIONS)return false
                    val remaining=deadline-after
                    if(remaining<=0)return false
                    wait(minOf(INTERVAL_MS,remaining))
                }
            }
        }
        return false
    }
}
