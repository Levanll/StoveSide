package cn.levanll.stoveside.service

import java.util.UUID

/** Exact process-local notification occurrence ledger. */
internal class AlarmDismissLedger {
    class Token internal constructor(internal val generation:Any,val nonce:String,val notificationId:Int,
        val stepId:Long,val dueAt:Long,internal val sound:Boolean,internal val requestNonce:String?,
        val cookId:Long,private val action:(Token)->Unit) {
        @Volatile internal var invalidated=false
        @Volatile internal var claimed=false
        @Volatile internal var requestAccepted=false
        private val invoked=java.util.concurrent.atomic.AtomicBoolean(false)
        internal fun act():Boolean {
            if(!claimed || !invoked.compareAndSet(false,true)) return false
            action(this)
            return !sound || requestAccepted
        }
    }
    private var generation=Any()
    private var revision=Any()
    private var writerEpoch=Any()
    private val writers=HashSet<Any>()
    @Synchronized fun beginWrite():Any=Any().also { writers.add(it);writerEpoch=Any() }
    @Synchronized fun finishWrite(ticket:Any) { check(writers.remove(ticket));writerEpoch=Any() }
    @Synchronized fun readEpoch():Any?=writerEpoch.takeIf { writers.isEmpty() }
    @Synchronized fun validRead(epoch:Any):Boolean=writers.isEmpty() && writerEpoch===epoch
    data class Occurrence(val cookId:Long,val stepId:Long,val dueAt:Long)
    private data class Key(val sound:Boolean,val id:Int)
    private val active=LinkedHashMap<Key,Token>()
    private val uncertain=LinkedHashMap<Occurrence,Token>()
    class PendingSound internal constructor(internal val generation:Any,val nonce:String,val stepId:Long,val dueAt:Long,
        val cookId:Long,internal val readEpoch:Any?)
    private val pending=LinkedHashMap<String,PendingSound>()
    @Synchronized fun generation():Any=generation
    @Synchronized fun revision():Any=revision
    @Synchronized fun sameGeneration(value:Any):Boolean=generation===value

    @Synchronized fun issue(id:Int,stepId:Long,dueAt:Long,sound:Boolean,cookId:Long=0,action:(Token)->Unit):Token {
        val token=Token(generation,UUID.randomUUID().toString(),id,stepId,dueAt,sound,null,cookId,action)
        active[Key(sound,id)]=token
        revision=Any()
        return token
    }
    @Synchronized fun revoke(token:Token) {
        if(active[Key(token.sound,token.notificationId)]===token) { active.remove(Key(token.sound,token.notificationId)); revision=Any() }
    }
    @Synchronized fun take(nonce:String,id:Int,stepId:Long,dueAt:Long):Token? {
        val token=listOfNotNull(active[Key(true,id)],active[Key(false,id)]).singleOrNull { it.nonce==nonce } ?: return null
        if(token.generation!==generation || token.stepId!=stepId || token.dueAt!=dueAt) return null
        if(token.claimed) return null
        token.claimed=true
        if(!token.sound) active.remove(Key(false,id))
        revision=Any()
        return token
    }
    @Synchronized fun takeSound(id:Int,stepId:Long,dueAt:Long,expectedGeneration:Any,requestNonce:String?=null):Token? {
        val token=active[Key(true,id)] ?: return null
        if(!token.sound || token.generation!==generation || expectedGeneration!==generation ||
            token.stepId!=stepId || token.dueAt!=dueAt || (requestNonce!=null && token.requestNonce!=requestNonce)) return null
        if(token.claimed) return null
        token.claimed=true;revision=Any()
        return token
    }
    @Synchronized fun completeSound(token:Token) {
        if(!token.sound || !token.claimed || token.generation!==generation) return
        token.requestAccepted=true
        val key=Key(true,token.notificationId)
        if(active[key]===token) { active.remove(key);revision=Any() }
    }
    data class SoundView(val stepId:Long,val dueAt:Long,val generation:Any)
    @Synchronized fun currentSound(id:Int):SoundView? = active[Key(true,id)]?.takeIf { it.generation===generation }
        ?.let { SoundView(it.stepId,it.dueAt,it.generation) }
    @Synchronized fun soundAckPending(id:Int,stepId:Long,dueAt:Long,expected:Any,requestNonce:String?):Boolean =
        (active[Key(true,id)]?.let { it.generation===expected && expected===generation && it.stepId==stepId &&
            it.dueAt==dueAt && (requestNonce==null || it.requestNonce==requestNonce) && it.claimed && !it.requestAccepted }==true) ||
        uncertain.values.any { it.generation===expected && expected===generation && it.notificationId==id &&
            it.stepId==stepId && it.dueAt==dueAt && (requestNonce==null || it.requestNonce==requestNonce) }
    @Synchronized fun detachUncertain(token:Token) {
        val key=Key(true,token.notificationId)
        if(active[key]===token) {
            active.remove(key);uncertain[Occurrence(token.cookId,token.stepId,token.dueAt)]=token;revision=Any()
        }
    }

    @Synchronized fun prepareSound(stepId:Long,dueAt:Long,cookId:Long=0,epoch:Any?=null):PendingSound? {
        if(epoch!=null && !validRead(epoch)) return null
        // Old read-derived requests cannot survive an ordinary writer. A fresh
        // actual running-row scan can re-admit the still-genuine occurrence.
        if(pending.values.removeAll { it.readEpoch!=null && !validRead(it.readEpoch) }) revision=Any()
        if(stepId<0 && (active.values.any { it.sound } || pending.isNotEmpty() || uncertain.isNotEmpty())) return null
        if(stepId>=0 && (active.values.any { it.sound && it.stepId>=0 } || pending.values.any { it.stepId>=0 } ||
            uncertain.containsKey(Occurrence(cookId,stepId,dueAt)))) return null
        val request=PendingSound(generation,UUID.randomUUID().toString(),stepId,dueAt,cookId,epoch)
        pending[request.nonce]=request;revision=Any();return request
    }
    @Synchronized fun pendingMatches(nonce:String?,stepId:Long,dueAt:Long):Boolean =
        nonce?.let { pending[it] }?.let { it.generation===generation && it.stepId==stepId && it.dueAt==dueAt }==true

    @Synchronized fun acceptSound(nonce:String?,id:Int,stepId:Long,dueAt:Long,action:(Token)->Unit):Token? {
        val request=nonce?.let { pending[it] } ?: return null
        if(request.generation!==generation || request.stepId!=stepId || request.dueAt!=dueAt) return null
        pending.remove(request.nonce);revision=Any()
        if(request.readEpoch!=null && !validRead(request.readEpoch)) return null
        if(stepId<0 && (active.values.any { it.sound && it.stepId>=0 } || pending.values.any { it.stepId>=0 })) return null
        if(stepId>=0 && active.values.any { it.sound && it.stepId>=0 }) return null
        val token=Token(generation,UUID.randomUUID().toString(),id,stepId,dueAt,true,request.nonce,request.cookId,action)
        active[Key(true,id)]=token;revision=Any();return token
    }
    @Synchronized fun rejectSound(nonce:String?,stepId:Long,dueAt:Long) {
        val request=nonce?.let { pending[it] } ?: return
        if(request.generation===generation && request.stepId==stepId && request.dueAt==dueAt) {
            pending.remove(request.nonce);revision=Any()
        }
    }
    @Synchronized fun revokeUnstarted(request:PendingSound) {
        if(pending[request.nonce]===request) { pending.remove(request.nonce);revision=Any() }
    }
    @Synchronized fun hasPending(stepId:Long,dueAt:Long,expectedGeneration:Any):Boolean =
        pending.values.any { it.generation===expectedGeneration && it.stepId==stepId && it.dueAt==dueAt }
    @Synchronized fun previewCurrent(request:PendingSound):Boolean = request.generation===generation &&
        (pending[request.nonce]===request || active.values.any { it.sound && it.requestNonce==request.nonce } ||
            (active.values.none { it.sound && it.stepId>=0 } && uncertain.values.any { it.requestNonce==request.nonce }))
    @Synchronized fun issueReadNotification(epoch:Any,id:Int,occurrence:Occurrence,action:(Token)->Unit):Token? {
        if(!validRead(epoch)) return null
        return issue(id,occurrence.stepId,occurrence.dueAt,false,occurrence.cookId,action)
    }
    // Scoped physical callbacks are invoked outside this monitor on Main.
    @Synchronized fun invalidate(cookId:Long,stepId:Long?,dueAt:Long?):List<Token> = invalidateWhere {
        it.cookId==cookId && (stepId==null || (it.stepId==stepId && it.dueAt==dueAt))
    }
    @Synchronized fun reconcile(epoch:Any,current:Set<Occurrence>):List<Token>? {
        if(!validRead(epoch)) return null
        return invalidateWhere { it !in current }
    }
    private fun invalidateWhere(matches:(Occurrence)->Boolean):List<Token> {
        if(pending.values.removeAll { it.stepId>=0 && matches(Occurrence(it.cookId,it.stepId,it.dueAt)) }) revision=Any()
        val result=mutableListOf<Token>()
        for(token in active.values.toList()) {
            if(token.stepId<0 || !matches(Occurrence(token.cookId,token.stepId,token.dueAt))) continue
            token.invalidated=true;token.claimed=true;revision=Any()
            if(!token.sound) active.remove(Key(false,token.notificationId))
            result.add(token)
        }
        return result
    }
    /** Actual caller must prove idle; intervening genuine token prevents rotation. */
    @Synchronized fun advanceIfUnchanged(expectedRevision:Any):Boolean {
        if(revision!==expectedRevision || pending.isNotEmpty() || uncertain.isNotEmpty()) return false
        active.clear()
        generation=Any(); revision=Any(); writerEpoch=Any()
        return true
    }
}

internal object AlarmDismissAuthority {
    private val ledger=AlarmDismissLedger()
    fun generation()=ledger.generation()
    fun revision()=ledger.revision()
    fun sameGeneration(value:Any)=ledger.sameGeneration(value)
    fun beginWriter()=ledger.beginWrite()
    fun finishWriter(ticket:Any)=ledger.finishWrite(ticket)
    fun readEpoch()=ledger.readEpoch()
    fun validRead(epoch:Any)=ledger.validRead(epoch)
    fun issueNotification(epoch:Any,id:Int,cookId:Long,stepId:Long,dueAt:Long,action:(AlarmDismissLedger.Token)->Unit)=
        ledger.issueReadNotification(epoch,id,AlarmDismissLedger.Occurrence(cookId,stepId,dueAt),action)
    fun cancelExact(cookId:Long,stepId:Long,dueAt:Long?) {
        ledger.invalidate(cookId,stepId,dueAt).forEach { it.act() }
    }
    fun cancelCook(cookId:Long) { ledger.invalidate(cookId,null,null).forEach { it.act() } }
    fun reconcile(epoch:Any,current:Set<AlarmDismissLedger.Occurrence>):Boolean {
        val invalid=ledger.reconcile(epoch,current) ?: return false
        invalid.forEach { it.act() };return ledger.validRead(epoch)
    }
    fun revoke(token:AlarmDismissLedger.Token)=ledger.revoke(token)
    fun detachUncertain(token:AlarmDismissLedger.Token)=ledger.detachUncertain(token)
    // A sound token may retire logically when a genuine newer occurrence owns
    // the shared sound. This does not report physical silence or reset health.
    fun completeSoundAfterTransfer(token:AlarmDismissLedger.Token)=ledger.completeSound(token)
    fun completeSoundAfterDrain(token:AlarmDismissLedger.Token)=ledger.completeSound(token)
    fun currentSound()=ledger.currentSound(Notifier.ID_ALARM)
    fun soundAckPending(stepId:Long,dueAt:Long,generation:Any,requestNonce:String?)=
        ledger.soundAckPending(Notifier.ID_ALARM,stepId,dueAt,generation,requestNonce)
    fun rejectSound(nonce:String?,stepId:Long,dueAt:Long)=ledger.rejectSound(nonce,stepId,dueAt)
    fun pendingMatches(nonce:String?,stepId:Long,dueAt:Long)=ledger.pendingMatches(nonce,stepId,dueAt)
    fun take(nonce:String,id:Int,stepId:Long,dueAt:Long)=ledger.take(nonce,id,stepId,dueAt)
    fun takeSound(stepId:Long,dueAt:Long,generation:Any,requestNonce:String?=null)=ledger.takeSound(Notifier.ID_ALARM,stepId,dueAt,generation,requestNonce)
    fun prepareSound(stepId:Long,dueAt:Long,cookId:Long,epoch:Any?):AlarmDismissLedger.PendingSound? {
        if(stepId>=0 && (cookId<=0 || epoch==null || AlarmAck.isAcked(stepId,dueAt))) return null
        return ledger.prepareSound(stepId,dueAt,cookId,epoch)
    }
    fun acceptSound(nonce:String?,id:Int,stepId:Long,dueAt:Long,action:(AlarmDismissLedger.Token)->Unit):AlarmDismissLedger.Token? {
        if(stepId>=0 && AlarmAck.isAcked(stepId,dueAt)) { ledger.rejectSound(nonce,stepId,dueAt);return null }
        return ledger.acceptSound(nonce,id,stepId,dueAt,action)
    }
    fun revokeUnstarted(request:AlarmDismissLedger.PendingSound)=ledger.revokeUnstarted(request)
    fun hasPending(stepId:Long,dueAt:Long,generation:Any)=ledger.hasPending(stepId,dueAt,generation)
    fun previewCurrent(request:AlarmDismissLedger.PendingSound)=ledger.previewCurrent(request)
    internal fun advanceIfUnchanged(revision:Any)=ledger.advanceIfUnchanged(revision)
}

/** Main-thread latest delivered Android start and exact acknowledged occurrence. */
internal class AlarmStopRequestState<T:Any> {
    private var latest:Int?=null
    private var pending:T?=null
    private var admitted:Int?=null
    private var resourcesKnown=true
    fun markResourcesUnconfirmed() { resourcesKnown=false }
    fun terminalDrainConfirmed(released:Boolean):Boolean=resourcesKnown && released
    fun delivered(id:Int) { latest=id }
    fun acknowledge(token:T) { if(pending!==token) { pending=token;admitted=null } }
    fun pending():T?=pending
    fun candidate(current:T?):Int?=latest?.takeIf { pending!=null && pending===current && admitted!=it }
    fun accepted(id:Int) { if(latest==id && pending!=null) admitted=id }
    fun clear() { pending=null;admitted=null }
}
