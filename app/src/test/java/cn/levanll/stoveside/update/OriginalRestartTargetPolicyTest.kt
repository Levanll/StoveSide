package cn.levanll.stoveside.update

import org.junit.Assert.*
import org.junit.Test

/** Synthetic policy only; no actual installed signer, marker, Session or PI. */
class OriginalRestartTargetPolicyTest {
    private val signer="a".repeat(64)
    private val set=requireNotNull(OriginalSignerSet.capture(listOf(signer)))
    private val pin=requireNotNull(OriginalSignerPin.fromTrustedEvidence(listOf(signer)))
    private val claim=OriginalInstallFenceWire.Claim("b".repeat(32),"1.0.7",8L,"1.0.10",11L,12345L,"c".repeat(64))
    private val known=OriginalInstallFenceWire.Known(claim.token,57)
    private val marker=OriginalInstallFenceWire.Observation.Held(claim,known,OriginalInstallFenceWire.Stage.CommitAttempted)
    private val target=OriginalInstalledEvidence("cn.levanll.stoveside","1.0.10",11L,set)

    @Test fun onlyExactTargetVersionAndActualCodeFullPinMatchesTerminalMarker() {
        assertTrue(OriginalRestartTargetPolicy.accepts(marker,target,pin))
        for(wrong in listOf<OriginalInstalledEvidence?>(null,target.copy(versionName="1.0.7",versionCode=8L),
            target.copy(versionCode=8L),target.copy(versionCode=12L),target.copy(versionName="1.0.11"),
            target.copy(packageName="cn.levanll.stoveside.next"),target.copy(packageName="cn.levanll.stoveside.debug"),
            target.copy(currentSigners=null),target.copy(currentSigners=OriginalSignerSet.capture(listOf("d".repeat(64)))),
            target.copy(currentSigners=OriginalSignerSet.capture(listOf(signer,"d".repeat(64)))))) {
            assertFalse(OriginalRestartTargetPolicy.accepts(marker,wrong,pin))
        }
    }

    @Test fun incompleteWrongLineageAndNonpositiveKnownIdNeverProveRestartTarget() {
        for(stage in listOf(OriginalInstallFenceWire.Stage.ClaimOnly,OriginalInstallFenceWire.Stage.Known,
            OriginalInstallFenceWire.Stage.ReadySourceCleared)) {
            assertFalse(OriginalRestartTargetPolicy.accepts(marker.copy(stage=stage),target,pin))
        }
        for(wrong in listOf(marker.copy(known=null),marker.copy(known=known.copy(sessionId=0)),
            marker.copy(known=known.copy(token="d".repeat(32))),
            marker.copy(claim=claim.copy(targetCode=8L)),marker.copy(claim=claim.copy(size=0L)))) {
            assertFalse(OriginalRestartTargetPolicy.accepts(wrong,target,pin))
        }
    }

    @Test fun exactRestartStatusNeverCancelsBeforeTargetAndKnownSessionAbsence() {
        val value=Any();val foreign=Any()
        fun exercise(targets:List<Boolean>,observations:List<Any?>,owns:(Any)->Boolean={true}):Pair<Boolean,Int> {
            var ti=0;var li=0;var cancels=0
            val result=OriginalRestartStatusPolicy.settle({targets[ti++]},{observations[li++]},owns,
                {a,b->a===b},{cancels++;true})
            return result to cancels
        }
        assertEquals(false to 0,exercise(listOf(false),emptyList()))
        assertEquals(true to 0,exercise(listOf(true),listOf(null,null)))
        assertEquals(false to 0,exercise(listOf(true),listOf(null,foreign)))
        assertEquals(false to 0,exercise(listOf(true),listOf(value),{false}))
        assertEquals(false to 0,exercise(listOf(true),listOf(value,foreign)))
        assertEquals(false to 0,exercise(listOf(true,false),listOf(value,value)))
        assertEquals(false to 0,exercise(listOf(true,true),listOf(value,value,foreign)))
        assertEquals(false to 0,exercise(listOf(true,true,false),listOf(value,value,value)))
        assertEquals(true to 1,exercise(listOf(true,true,true),listOf(value,value,value,null,null)))
        assertEquals(false to 1,exercise(listOf(true,true,true),listOf(value,value,value,foreign)))
    }

    @Test fun exactTerminalCancellationThrowNeverRetriesOrClaimsAbsence() {
        val value=Any();var lookups=0;var cancels=0
        val failure=java.util.concurrent.CancellationException("synthetic terminal cancel lost")
        try {
            OriginalRestartStatusPolicy.settle({true},{lookups++;value},{true},{a,b->a===b},
                {cancels++;throw failure})
            fail("uncertain cancellation published")
        } catch(t:Throwable){assertSame(failure,t)}
        assertEquals(3,lookups);assertEquals(1,cancels)
    }

    @Test fun sameSignerVersionCannotSubstituteDifferentArtifactBytes() {
        val exact=AndroidOriginalArchiveInspector.InstalledArtifact(target,claim.size,claim.sha256)
        assertTrue(OriginalRestartTargetPolicy.acceptsArtifact(marker,exact,pin))
        assertFalse(OriginalRestartTargetPolicy.acceptsArtifact(marker,exact.copy(bytes=claim.size+1),pin))
        assertFalse(OriginalRestartTargetPolicy.acceptsArtifact(marker,exact.copy(sha256="d".repeat(64)),pin))
        assertFalse(OriginalRestartTargetPolicy.acceptsArtifact(marker,null,pin))
    }

    @Test fun exactCapturedRootIdentityRejectsAnyReplacementOrMissingAnchor() {
        val exact=listOf(AndroidOriginalInstallFenceStore.Node(1,11),AndroidOriginalInstallFenceStore.Node(1,12),
            AndroidOriginalInstallFenceStore.Node(1,13))
        assertTrue(AndroidOriginalInstallFenceStore.restartRootsMatch(exact,exact.toList()))
        for(index in exact.indices) {
            val replaced=exact.toMutableList()
            replaced[index]=AndroidOriginalInstallFenceStore.Node(1,99)
            assertFalse(AndroidOriginalInstallFenceStore.restartRootsMatch(exact,replaced))
        }
        assertFalse(AndroidOriginalInstallFenceStore.restartRootsMatch(exact,exact.dropLast(1)))
    }
}
