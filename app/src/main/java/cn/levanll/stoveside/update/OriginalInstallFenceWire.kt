package cn.levanll.stoveside.update

/**
 * Inactive strict wire for an original updater durable fence. Each of the four
 * slots is a separate immutable, exclusive private file written by a future
 * trusted store in order. This pure codec does no I/O and grants no permission
 * to allocate, commit, resume, abandon or clear any Android session.
 */
internal object OriginalInstallFenceWire {
    private const val PACKAGE="cn.levanll.stoveside"
    private const val PIN="c09306235b252a4176b68fe0a42094710a271bcf5140cfb2feac96c97a4b5e1a"
    const val MAX_SLOT_BYTES=1024
    private val tokenPattern=Regex("[0-9a-f]{32}")
    private val digestPattern=Regex("[0-9a-f]{64}")
    private val numberPattern=Regex("[1-9][0-9]{0,18}")

    data class Claim(
        val token:String,
        val priorVersion:String,val priorCode:Long,
        val targetVersion:String,val targetCode:Long,
        val size:Long,val sha256:String,
    )
    data class Known(val token:String,val sessionId:Int)
    /** Future trusted worker writes only after verified staged readback AND
     * exact source private-file disposal; does not itself prove either. */
    data class Ready(val token:String,val sessionId:Int,val size:Long,val sha256:String)
    /** Write durably before final commit reservation. A disk marker is never
     * commit authority, including when it belongs to the current process. */
    data class CommitAttempted(val token:String,val sessionId:Int)

    enum class Stage { ClaimOnly, Known, ReadySourceCleared, CommitAttempted }
    sealed interface Observation {
        data object NoSlotsObserved:Observation
        data object InvalidOrIncomplete:Observation
        data class Held(val claim:Claim,val known:Known?,val stage:Stage):Observation
    }

    private fun positive(raw:String):Long? =
        if(numberPattern.matches(raw)) raw.toLongOrNull()?.takeIf { it>0L } else null
    private fun id(raw:String):Int?=positive(raw)?.takeIf { it<=Int.MAX_VALUE }?.toInt()
    private fun token(raw:String)=tokenPattern.matches(raw)
    private fun version(raw:String):List<Int>? {
        if(raw.length !in 5..32 || parseCanonicalUpdateVersion("v$raw")!=raw)return null
        return raw.split('.').map { it.toIntOrNull() ?: return null }
    }
    private fun newer(prior:String,target:String):Boolean {
        val a=version(prior)?:return false;val b=version(target)?:return false
        for(i in 0..2) if(a[i]!=b[i])return b[i]>a[i]
        return false
    }
    private fun valid(c:Claim)=token(c.token) && c.priorCode>0 && c.targetCode>c.priorCode &&
        newer(c.priorVersion,c.targetVersion) && c.size in 1L..OriginalReleaseMetadata.MAX_APK_BYTES &&
        digestPattern.matches(c.sha256)
    private fun valid(k:Known)=token(k.token)&&k.sessionId>0
    private fun valid(r:Ready)=token(r.token)&&r.sessionId>0&&
        r.size in 1L..OriginalReleaseMetadata.MAX_APK_BYTES&&digestPattern.matches(r.sha256)
    private fun valid(c:CommitAttempted)=token(c.token)&&c.sessionId>0

    private fun encode(fields:List<String>):ByteArray=
        fields.joinToString("|",postfix="\n").toByteArray(Charsets.US_ASCII).also {
            check(it.size<=MAX_SLOT_BYTES)
        }

    fun encodeClaim(c:Claim):ByteArray?=if(!valid(c))null else encode(listOf(
        "STOVE_UPDATE_FENCE_V1","CLAIM",c.token,PACKAGE,PIN,c.priorVersion,c.priorCode.toString(),
        c.targetVersion,c.targetCode.toString(),c.size.toString(),c.sha256))
    fun encodeKnown(k:Known):ByteArray?=if(!valid(k))null else encode(listOf(
        "STOVE_UPDATE_FENCE_V1","KNOWN",k.token,k.sessionId.toString()))
    fun encodeReady(r:Ready):ByteArray?=if(!valid(r))null else encode(listOf(
        "STOVE_UPDATE_FENCE_V1","READY",r.token,r.sessionId.toString(),r.size.toString(),r.sha256,"SOURCE_CLEARED"))
    fun encodeCommit(c:CommitAttempted):ByteArray?=if(!valid(c))null else encode(listOf(
        "STOVE_UPDATE_FENCE_V1","COMMIT_ATTEMPTED",c.token,c.sessionId.toString()))

    /** Reject every noncanonical byte or delimiter before any field coercion. */
    private fun fields(bytes:ByteArray,kind:String,count:Int):List<String>? {
        if(bytes.size !in 1..MAX_SLOT_BYTES || bytes.last()!=10.toByte())return null
        if(bytes.dropLast(1).any { it.toInt() !in 33..126 })return null
        val parts=String(bytes,Charsets.US_ASCII).dropLast(1).split('|')
        if(parts.size!=count || parts.any { it.isEmpty() } ||
            parts[0]!="STOVE_UPDATE_FENCE_V1" || parts[1]!=kind)return null
        return parts
    }

    fun decodeClaim(bytes:ByteArray):Claim? {
        val f=fields(bytes,"CLAIM",11)?:return null
        if(f[3]!=PACKAGE||f[4]!=PIN)return null
        val value=Claim(f[2],f[5],positive(f[6])?:return null,f[7],positive(f[8])?:return null,
            positive(f[9])?:return null,f[10])
        return value.takeIf(::valid)
    }
    fun decodeKnown(bytes:ByteArray):Known? {
        val f=fields(bytes,"KNOWN",4)?:return null
        return Known(f[2],id(f[3])?:return null).takeIf(::valid)
    }
    fun decodeReady(bytes:ByteArray):Ready? {
        val f=fields(bytes,"READY",7)?:return null
        if(f[6]!="SOURCE_CLEARED")return null
        return Ready(f[2],id(f[3])?:return null,positive(f[4])?:return null,f[5]).takeIf(::valid)
    }
    fun decodeCommit(bytes:ByteArray):CommitAttempted? {
        val f=fields(bytes,"COMMIT_ATTEMPTED",4)?:return null
        return CommitAttempted(f[2],id(f[3])?:return null).takeIf(::valid)
    }

    /**
     * Exact fixed-slot observation only. null means trusted store observed
     * absent (not an I/O failure); any read error must be reported outside
     * this codec as HOLD. The result never authorizes a new session or resume.
     * Partial write, missing predecessor, mismatched token or ID fail closed.
     */
    fun observe(claim:ByteArray?,known:ByteArray?,ready:ByteArray?,commit:ByteArray?):Observation {
        if(claim==null && known==null && ready==null && commit==null)return Observation.NoSlotsObserved
        val c=claim?.let(::decodeClaim)?:return Observation.InvalidOrIncomplete
        if(known==null) return if(ready==null&&commit==null)Observation.Held(c,null,Stage.ClaimOnly)
            else Observation.InvalidOrIncomplete
        val k=decodeKnown(known)?:return Observation.InvalidOrIncomplete
        if(k.token!=c.token)return Observation.InvalidOrIncomplete
        if(ready==null)return if(commit==null)Observation.Held(c,k,Stage.Known)
            else Observation.InvalidOrIncomplete
        val r=decodeReady(ready)?:return Observation.InvalidOrIncomplete
        if(r.token!=c.token || r.sessionId!=k.sessionId || r.size!=c.size || r.sha256!=c.sha256)
            return Observation.InvalidOrIncomplete
        if(commit==null)return Observation.Held(c,k,Stage.ReadySourceCleared)
        val m=decodeCommit(commit)?:return Observation.InvalidOrIncomplete
        if(m.token!=c.token || m.sessionId!=k.sessionId)return Observation.InvalidOrIncomplete
        return Observation.Held(c,k,Stage.CommitAttempted)
    }
}
