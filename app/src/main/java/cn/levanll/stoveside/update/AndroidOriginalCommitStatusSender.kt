package cn.levanll.stoveside.update

import android.app.PendingIntent
import android.content.IntentSender
import android.os.Build
import android.os.Process
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Dormant private status-capability consumer. No constructor factory, actual
 * PendingIntent acquisition, receiver registration, cancellation or OS send.
 * Future exact callback actor must prove ownership/physical disposition across
 * acquisition/unused retirement/actual drain before adding a factory.
 * Never accept a raw externally supplied IntentSender in the native stage.
 */
internal class AndroidOriginalCommitStatusSender private constructor(
    private val address:OriginalInstallCallbackParser.Address,
    private val worker:OriginalUpdateProcessSession.Worker,
    private val pending:PendingIntent,
) {
    /** A report, not standalone authority; the actual inspector retains and
     * validates this exact Taken reference in its private final admission. */
    internal class Taken internal constructor(internal val sender:IntentSender)
    private val used=AtomicBoolean(false)
    private fun exact(expected:OriginalInstallCallbackParser.Address,current:OriginalUpdateProcessSession.Worker):Boolean =
        worker===current&&address.ownPackage=="cn.levanll.stoveside"&&address.ownPackage==expected.ownPackage&&
            address.sessionId==expected.sessionId&&address.component==expected.component&&
            address.action==expected.action&&address.data==expected.data

    internal fun take(expected:OriginalInstallCallbackParser.Address,current:OriginalUpdateProcessSession.Worker):Taken? {
        if(Build.VERSION.SDK_INT!=34||!exact(expected,current)||!used.compareAndSet(false,true))return null
        try {
            current.checkpoint()
            if(pending.creatorPackage!=address.ownPackage||pending.creatorUid!=Process.myUid()||
                pending.creatorUserHandle!=Process.myUserHandle()||pending.isImmutable||!pending.isBroadcast) {
                current.unconfirmed()
                return null
            }
            val sender=pending.intentSender
            current.checkpoint()
            return Taken(sender)
        } catch(t:Throwable) {
            current.unconfirmed()
            if(t is CancellationException||t !is Exception)throw t
            return null
        }
    }
}
