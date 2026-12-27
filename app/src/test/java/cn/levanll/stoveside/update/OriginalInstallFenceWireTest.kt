package cn.levanll.stoveside.update

import org.junit.Assert.*
import org.junit.Test

class OriginalInstallFenceWireTest {
    private val w=OriginalInstallFenceWire
    private val token="0123456789abcdef0123456789abcdef"
    private val d="a".repeat(64)
    private val claim=OriginalInstallFenceWire.Claim(token,"1.0.7",8,"1.0.10",11,1000,d)
    private val known=OriginalInstallFenceWire.Known(token,123)
    private val ready=OriginalInstallFenceWire.Ready(token,123,1000,d)
    private val commit=OriginalInstallFenceWire.CommitAttempted(token,123)
    private val c get()=checkNotNull(w.encodeClaim(claim))
    private val k get()=checkNotNull(w.encodeKnown(known))
    private val r get()=checkNotNull(w.encodeReady(ready))
    private val m get()=checkNotNull(w.encodeCommit(commit))
    private val invalid=OriginalInstallFenceWire.Observation.InvalidOrIncomplete

    @Test fun exactCanonicalRoundTripAllSlots() {
        assertEquals(claim,w.decodeClaim(c));assertEquals(known,w.decodeKnown(k))
        assertEquals(ready,w.decodeReady(r));assertEquals(commit,w.decodeCommit(m))
        assertArrayEquals(c,checkNotNull(w.encodeClaim(checkNotNull(w.decodeClaim(c)))))
        assertArrayEquals(k,checkNotNull(w.encodeKnown(checkNotNull(w.decodeKnown(k)))))
        assertArrayEquals(r,checkNotNull(w.encodeReady(checkNotNull(w.decodeReady(r)))))
        assertArrayEquals(m,checkNotNull(w.encodeCommit(checkNotNull(w.decodeCommit(m)))))
        assertTrue(String(c,Charsets.US_ASCII).contains("|cn.levanll.stoveside|"))
        assertTrue(String(c,Charsets.US_ASCII).contains("|c09306235b252a4176b68fe0a42094710a271bcf5140cfb2feac96c97a4b5e1a|"))
    }

    @Test fun allSixteenPresenceCombinationsHoldOrNoSlots() {
        for(mask in 0..15) {
            val observed=w.observe(c.takeIf { mask and 1!=0 },k.takeIf { mask and 2!=0 },
                r.takeIf { mask and 4!=0 },m.takeIf { mask and 8!=0 })
            val expected=when(mask) {
                0->OriginalInstallFenceWire.Observation.NoSlotsObserved
                1->OriginalInstallFenceWire.Observation.Held(claim,null,OriginalInstallFenceWire.Stage.ClaimOnly)
                3->OriginalInstallFenceWire.Observation.Held(claim,known,OriginalInstallFenceWire.Stage.Known)
                7->OriginalInstallFenceWire.Observation.Held(claim,known,OriginalInstallFenceWire.Stage.ReadySourceCleared)
                15->OriginalInstallFenceWire.Observation.Held(claim,known,OriginalInstallFenceWire.Stage.CommitAttempted)
                else->invalid
            }
            assertEquals("mask $mask",expected,observed)
        }
    }

    @Test fun everyProperPrefixOfEachSlotIsInvalid() {
        val slots=listOf(c,k,r,m)
        for((i,slot) in slots.withIndex()) {
            for(n in 0 until slot.size) {
                val input=slots.mapIndexed { j,b -> if(j==i)b.copyOf(n) else b }
                assertSame(invalid,w.observe(input[0],input[1],input[2],input[3]))
            }
        }
    }

    @Test fun noncanonicalBytesAndGrammarRejected() {
        val raw=String(c,Charsets.US_ASCII)
        val bad=listOf(raw.replace("\n","\r\n"),raw+"\n",raw.dropLast(1),
            raw.replace("|CLAIM|","||CLAIM|"),raw.replace("|CLAIM|","|claim|"),
            raw.replace("|cn.levanll.stoveside|","|cn.levanll.stoveside.next|"),
            raw.replace("|8|","|08|"),raw.replace("|8|","|+8|"),
            raw.replace("|8|","|8e0|"),raw.replace("|8|","| 8|"),
            raw.replace("|8|","|9223372036854775808|"),
            raw.replace("|a","|\u0000a"),raw.replace("|a","|\u200Ba"),
            raw.replace("|c09306235","|d09306235"))
        for(x in bad)assertNull(x,w.decodeClaim(x.toByteArray(Charsets.UTF_8)))
        assertNull(w.decodeClaim(ByteArray(w.MAX_SLOT_BYTES+1){65}))
        assertNull(w.decodeClaim(c.copyOf().also { it[0]=0x80.toByte() }))
    }

    @Test fun exactVersionAndCodeNotInferred() {
        assertNull(w.encodeClaim(claim.copy(priorCode=0)))
        assertNull(w.encodeClaim(claim.copy(targetCode=8)))
        assertNull(w.encodeClaim(claim.copy(targetCode=7)))
        assertNull(w.encodeClaim(claim.copy(targetVersion="1.0.7")))
        assertNull(w.encodeClaim(claim.copy(targetVersion="1.0.6")))
        assertNull(w.encodeClaim(claim.copy(targetVersion="01.0.10")))
        assertNull(w.encodeClaim(claim.copy(targetVersion="1.0.10-beta")))
        val explicit=claim.copy(targetCode=Long.MAX_VALUE)
        assertEquals(explicit,w.decodeClaim(checkNotNull(w.encodeClaim(explicit))))
    }

    @Test fun exactSizesDigestsIdsAndTokens() {
        assertNull(w.encodeClaim(claim.copy(size=0)))
        assertNull(w.encodeClaim(claim.copy(size=OriginalReleaseMetadata.MAX_APK_BYTES+1)))
        assertNull(w.encodeClaim(claim.copy(sha256="A".repeat(64))))
        assertNull(w.encodeClaim(claim.copy(token=token.uppercase())))
        assertNull(w.encodeKnown(known.copy(sessionId=0)))
        assertNull(w.encodeReady(ready.copy(sessionId=-1)))
        assertNull(w.encodeCommit(commit.copy(token="")))
        val max=known.copy(sessionId=Int.MAX_VALUE)
        assertEquals(max,w.decodeKnown(checkNotNull(w.encodeKnown(max))))
        assertNull(w.decodeKnown(String(k,Charsets.US_ASCII).replace("|123\n","|2147483648\n").toByteArray()))
    }

    @Test fun crossSlotExactOpaqueTokenAndSession() {
        val other="f".repeat(32)
        assertSame(invalid,w.observe(c,w.encodeKnown(known.copy(token=other)),r,m))
        assertSame(invalid,w.observe(c,k,w.encodeReady(ready.copy(token=other)),m))
        assertSame(invalid,w.observe(c,k,r,w.encodeCommit(commit.copy(token=other))))
        assertSame(invalid,w.observe(c,k,w.encodeReady(ready.copy(sessionId=124)),m))
        assertSame(invalid,w.observe(c,k,r,w.encodeCommit(commit.copy(sessionId=124))))
        assertSame(invalid,w.observe(c,k,w.encodeReady(ready.copy(size=1001)),m))
        assertSame(invalid,w.observe(c,k,w.encodeReady(ready.copy(sha256="b".repeat(64))),m))
    }

    @Test fun sourceClearedWitnessCannotBeOmittedOrSubstituted() {
        val raw=String(r,Charsets.US_ASCII)
        assertNull(w.decodeReady(raw.replace("SOURCE_CLEARED","SOURCE_UNKNOWN").toByteArray()))
        assertNull(w.decodeReady(raw.replace("|SOURCE_CLEARED","").toByteArray()))
        assertSame(invalid,w.observe(c,k,null,m))
        assertSame(invalid,w.observe(c,k,raw.replace("SOURCE_CLEARED","SOURCE_UNKNOWN").toByteArray(),m))
    }

    @Test fun wrongSlotAndInputMutationDoNotMintAuthority() {
        assertSame(invalid,w.observe(k,c,r,m))
        assertSame(invalid,w.observe(c,k,m,r))
        val mutable=c
        val old=w.observe(mutable,k,r,m)
        mutable.fill(0)
        assertEquals(OriginalInstallFenceWire.Observation.Held(claim,known,OriginalInstallFenceWire.Stage.CommitAttempted),old)
        assertSame(invalid,w.observe(mutable,k,r,m))
        // Observed bytes model reports Held; never returns session/commit
        // authority, and a fresh observation is required after I/O.
        assertEquals(old,w.observe(c,k,r,m))
    }

    @Test fun cleanupDeletionOrderNeverReportsNoSlotsUntilClaimGone() {
        // Terminal cleanup removes commit -> ready -> known -> claim; a
        // process death between removals keeps an explicit Held state.
        assertTrue(w.observe(c,k,r,m) is OriginalInstallFenceWire.Observation.Held)
        assertTrue(w.observe(c,k,r,null) is OriginalInstallFenceWire.Observation.Held)
        assertTrue(w.observe(c,k,null,null) is OriginalInstallFenceWire.Observation.Held)
        assertTrue(w.observe(c,null,null,null) is OriginalInstallFenceWire.Observation.Held)
        assertSame(OriginalInstallFenceWire.Observation.NoSlotsObserved,w.observe(null,null,null,null))
        assertSame(invalid,w.observe(null,k,r,m))
    }
}
