package cn.levanll.stoveside.update

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class OriginalArchiveEligibilityTest {
    private val packageName = "cn.levanll.stoveside"
    private val api = "https://api.github.com/repos/Levanll/StoveSide/releases"
    private val web = "https://github.com/Levanll/StoveSide/releases"
    // Deliberately synthetic digest values; no actual original or debug certificate pin.
    private val signerA = "a".repeat(64)
    private val signerB = "b".repeat(64)
    private val signerC = "c".repeat(64)
    private val apkDigest = "d".repeat(64)
    private val checksumDigest = "e".repeat(64)
    private fun set(vararg values: String) = checkNotNull(OriginalSignerSet.capture(values.toList()))
    private fun pin(vararg values: String) = checkNotNull(OriginalSignerPin.fromTrustedEvidence(values.toList()))
    private val trusted get() = pin(signerA,signerB)
    private val installed get() = OriginalInstalledEvidence(packageName,"1.0.7",8L,set(signerB,signerA))
    private val archive get() = OriginalArchiveEvidence(packageName,"1.0.10",11L,set(signerA,signerB),true,true)

    private fun descriptor(version: String = "1.0.10"): OriginalReleaseMetadata.Descriptor {
        val tag = "v$version"
        fun asset(id: Long, name: String, size: Long, digest: String) =
            OriginalReleaseMetadata.Asset(id,name,size,digest,"$api/assets/$id","$web/download/$tag/$name")
        return OriginalReleaseMetadata.Descriptor(10L,tag,version,"Synthetic",
            asset(20L,"StoveSide-$version.apk",12345L,apkDigest),
            asset(30L,"SHA256SUMS",88L,checksumDigest))
    }
    private fun check(d: OriginalReleaseMetadata.Descriptor = descriptor()) =
        OriginalUpdateCheckProtocol.Result.Verified(d) // synthetic internal caller assertion only
    private fun <T> allowed(result: OriginalEligibility<T>): T = (result as OriginalEligibility.Allowed<T>).value
    private fun denied(reason: OriginalEligibilityFailure, result: OriginalEligibility<*>) {
        assertEquals(OriginalEligibility.Denied(reason),result)
    }
    private fun file(token: OriginalFileToken) = OriginalFileEvidence(token,true,true,true,true,12345L,apkDigest)

    private fun owner() = OriginalArchiveEligibilityOwner {}
    private fun publish(o: OriginalArchiveEligibilityOwner, value: OriginalUpdateCheckProtocol.Result.Verified = check(), local: String = "1.0.7"): OriginalEligibility<OriginalArchiveEligibilityOwner.Offer> =
        o.publishOffer(allowed(o.beginCheck(local)),value)
    private fun offer(o: OriginalArchiveEligibilityOwner) = allowed(publish(o))
    private fun download(o: OriginalArchiveEligibilityOwner) = allowed(o.beginDownload(offer(o),trusted,installed))
    private fun accepted(o: OriginalArchiveEligibilityOwner): OriginalArchiveEligibilityOwner.Accepted {
        val ticket=download(o)
        return allowed(o.acceptDownload(ticket,trusted,installed,archive,file(ticket.fileToken)))
    }

    @Test fun exactFullSignerSetsAndFreshOneUseExplicitHandoff() {
        val o=owner()
        val offer=offer(o)
        val d=allowed(o.beginDownload(offer,trusted,installed))
        val observed=file(d.fileToken)
        val ready=allowed(o.acceptDownload(d,trusted,installed,archive,observed))
        denied(OriginalEligibilityFailure.StaleOwner,o.acceptDownload(d,trusted,installed,archive,observed))
        val first=allowed(o.prepareInstall(ready,trusted,installed,archive,observed))
        assertTrue(o.consumeInstall(first))
        assertFalse(o.consumeInstall(first))
        // Another explicit fresh check may issue another one-use marker, never replay the old one.
        val second=allowed(o.prepareInstall(ready,trusted,installed,archive,observed))
        assertFalse(o.consumeInstall(first))
        assertTrue(o.consumeInstall(second))
        assertFalse(o.consumeInstall(second))
    }

    @Test fun actualVersionCodeIsIndependentOfTagAndSupportsPositiveLongOrder() {
        val o=owner()
        val current=installed.copy(versionCode=1L shl 32)
        val newer=archive.copy(versionCode=(1L shl 32)+100)
        val d=allowed(o.beginDownload(offer(o),trusted,current))
        val f=file(d.fileToken)
        val ready=allowed(o.acceptDownload(d,trusted,current,newer,f))
        assertTrue(o.consumeInstall(allowed(o.prepareInstall(ready,trusted,current,newer,f))))
        // For the same semantic target, a different actual positive higher code is valid on
        // initial acceptance, not inferred from the final component of the tag.
        val other=owner()
        val ticket=download(other)
        assertTrue(other.acceptDownload(ticket,trusted,installed,archive.copy(versionCode=100L),
            file(ticket.fileToken)) is OriginalEligibility.Allowed<*>)
    }

    @Test fun boundedSignerWitnessRejectsMalformedGrowthDuplicatesAndKeepsImmutableCopy() {
        assertNull(OriginalSignerSet.capture(null))
        assertNull(OriginalSignerSet.capture(emptyList<String>()))
        assertNull(OriginalSignerSet.capture(listOf(signerA,signerA)))
        assertNull(OriginalSignerSet.capture(listOf(signerA.uppercase())))
        assertNull(OriginalSignerSet.capture(listOf(" $signerA")))
        assertNull(OriginalSignerSet.capture(listOf("a".repeat(63))))
        assertNull(OriginalSignerSet.capture(listOf(123)))
        assertNull(OriginalSignerSet.capture(listOf(null)))
        assertNull(OriginalSignerPin.fromTrustedEvidence(emptyList<String>()))
        val eight=(0..7).map { it.toString(16).repeat(64) }
        assertNotNull(OriginalSignerSet.capture(eight))
        val nine=(0..8).map { it.toString(16).repeat(64) }
        assertNull(OriginalSignerSet.capture(nine))
        val mutable=mutableListOf(signerA,signerB)
        val snapshot=checkNotNull(OriginalSignerSet.capture(mutable))
        mutable[0]=signerC
        mutable.add(signerC)
        assertEquals(set(signerB,signerA),snapshot)
        assertNotEquals(OriginalSignerSet.capture(mutable),snapshot)
        val pinInput=mutableListOf(signerA,signerB)
        val pinned=checkNotNull(OriginalSignerPin.fromTrustedEvidence(pinInput))
        pinInput.clear()
        assertEquals(set(signerA,signerB),pinned.fullCurrent)

        var consumed=0
        val growth=object : List<String> by nine {
            override val size=8
            override fun iterator(): Iterator<String> {
                val i=nine.iterator()
                return object : Iterator<String> {
                    override fun hasNext()=i.hasNext()
                    override fun next(): String { consumed++; return i.next() }
                }
            }
        }
        assertNull(OriginalSignerSet.capture(growth))
        assertEquals(8,consumed)
        val short=object : List<String> by listOf(signerA) { override val size=2 }
        assertNull(OriginalSignerSet.capture(short))
        val throws=object : List<String> by listOf(signerA) {
            override fun iterator(): Iterator<String> = throw IllegalStateException("synthetic")
        }
        assertNull(OriginalSignerSet.capture(throws))
        var sizes=0
        val changed=object : List<String> by listOf(signerA) {
            override val size: Int get()=if (++sizes==1) 1 else 2
            override fun iterator()=listOf(signerA).iterator()
        }
        assertNull(OriginalSignerSet.capture(changed))
        val cancelled=object : List<String> by listOf(signerA) {
            override fun iterator(): Iterator<String> = throw CancellationException("synthetic")
        }
        try { OriginalSignerSet.capture(cancelled); fail("Expected cancellation") }
        catch (_: CancellationException) { }
    }

    @Test fun unconfiguredPinAndExactCurrentInstalledFullSetBeforeDownload() {
        val o=owner(); val offer=offer(o)
        denied(OriginalEligibilityFailure.TrustUnavailable,o.beginDownload(offer,null,installed))
        for (bad in listOf(null, installed.copy(packageName="cn.levanll.stoveside.debug"),
            installed.copy(packageName="cn.levanll.stoveside.next"),installed.copy(packageName="other"),
            installed.copy(versionName="v1.0.7"),installed.copy(versionName="1.0.8"),
            installed.copy(versionName=null),installed.copy(versionCode=0L),installed.copy(versionCode=-1L),
            installed.copy(versionCode=null))) {
            denied(OriginalEligibilityFailure.InstalledMismatch,o.beginDownload(offer,trusted,bad))
        }
        for (bad in listOf(null,set(signerA),set(signerA,signerB,signerC),set(signerB,signerC))) {
            denied(OriginalEligibilityFailure.SignerMismatch,o.beginDownload(offer,trusted,installed.copy(currentSigners=bad)))
        }
        denied(OriginalEligibilityFailure.SignerMismatch,o.beginDownload(offer,pin(signerA),installed))
        val good=allowed(o.beginDownload(offer,trusted,installed))
        denied(OriginalEligibilityFailure.StaleOwner,o.beginDownload(offer,trusted,installed))
        assertTrue(o.acceptDownload(good,trusted,installed,archive,file(good.fileToken)) is OriginalEligibility.Allowed<*>)
    }

    @Test fun descriptorIdentityAndNewerSemanticGateCannotBeInferredFromCode() {
        val o=owner(); val d=descriptor()
        for (bad in listOf(d.copy(id=0),d.copy(tag="v1.0.09"),
            d.copy(versionName="1.0.9"),d.copy(apk=d.apk.copy(id=d.checksum.id)),
            d.copy(apk=d.apk.copy(name="other.apk")),d.copy(apk=d.apk.copy(size=0)),
            d.copy(apk=d.apk.copy(size=OriginalReleaseMetadata.MAX_APK_BYTES+1)),
            d.copy(apk=d.apk.copy(sha256=apkDigest.uppercase())),
            d.copy(apk=d.apk.copy(apiUrl="https://example.invalid")),
            d.copy(checksum=d.checksum.copy(name="SHA256SUMS.txt")),
            d.copy(checksum=d.checksum.copy(size=513)))) {
            denied(OriginalEligibilityFailure.InvalidMetadata,publish(o,check(bad)))
        }
        for (badLocal in listOf("v1.0.7","01.0.7","1.0","1.0.7-beta","2147483648.0.0")) {
            denied(OriginalEligibilityFailure.InvalidMetadata,o.beginCheck(badLocal))
        }
        denied(OriginalEligibilityFailure.NotNewer,publish(o,check(descriptor("1.0.7"))))
        denied(OriginalEligibilityFailure.NotNewer,publish(o,check(descriptor("1.0.6"))))
        assertTrue(publish(o) is OriginalEligibility.Allowed<*>)
    }

    @Test fun wrongArchiveActualMetadataSignerAndCodeRejectAfterExactFile() {
        fun attempt(bad: OriginalArchiveEvidence?, expected: OriginalEligibilityFailure) {
            val o=owner(); val d=download(o)
            denied(expected,o.acceptDownload(d,trusted,installed,bad,file(d.fileToken)))
            denied(OriginalEligibilityFailure.StaleOwner,o.acceptDownload(d,trusted,installed,archive,file(d.fileToken)))
        }
        for (bad in listOf(null,archive.copy(packageName="cn.levanll.stoveside.debug"),
            archive.copy(packageName="cn.levanll.stoveside.next"),archive.copy(packageName="other"),
            archive.copy(versionName="1.0.11"),archive.copy(versionName="v1.0.10"),
            archive.copy(monolithic=false),archive.copy(monolithic=null),archive.copy(versionCode=0L),
            archive.copy(versionCode=-1L),archive.copy(versionCode=null))) {
            attempt(bad,OriginalEligibilityFailure.ArchiveMismatch)
        }
        for (bad in listOf(null,set(signerA),set(signerA,signerB,signerC),set(signerB,signerC))) {
            attempt(archive.copy(currentSigners=bad),OriginalEligibilityFailure.SignerMismatch)
        }
        attempt(archive.copy(versionCode=8L),OriginalEligibilityFailure.NotNewer)
        attempt(archive.copy(versionCode=7L),OriginalEligibilityFailure.NotNewer)
    }

    @Test fun exactOwnedFileAndFreshInstalledObservationRequiredForDownloadAcceptance() {
        fun attempt(change: (OriginalFileEvidence)->OriginalFileEvidence?) {
            val o=owner(); val d=download(o); val f=file(d.fileToken)
            denied(OriginalEligibilityFailure.FileMismatch,o.acceptDownload(d,trusted,installed,archive,change(f)))
            denied(OriginalEligibilityFailure.StaleOwner,o.acceptDownload(d,trusted,installed,archive,f))
        }
        attempt { null }
        attempt { it.copy(token=OriginalFileToken()) }
        attempt { it.copy(canonicalDirectChild=false) }
        attempt { it.copy(canonicalDirectChild=null) }
        attempt { it.copy(regularNonLink=false) }
        attempt { it.copy(regularNonLink=null) }
        attempt { it.copy(fullyClosed=false) }
        attempt { it.copy(readbackComplete=false) }
        attempt { it.copy(length=12344L) }
        attempt { it.copy(length=12346L) }
        attempt { it.copy(length=null) }
        attempt { it.copy(sha256=checksumDigest) }
        attempt { it.copy(sha256=apkDigest.uppercase()) }
        val o=owner(); val d=download(o)
        denied(OriginalEligibilityFailure.FreshObservationChanged,
            o.acceptDownload(d,trusted,installed.copy(versionCode=9L),archive,file(d.fileToken)))
        val p=owner(); val pd=download(p)
        denied(OriginalEligibilityFailure.SignerMismatch,
            p.acceptDownload(pd,pin(signerA),installed,archive,file(pd.fileToken)))
    }

    @Test fun fullSignatureVerificationMustBeAffirmativeAtAdmissionAndFreshInstall() {
        for (verified in listOf(null,false)) {
            val o=owner(); val d=download(o)
            val f=file(d.fileToken)
            denied(OriginalEligibilityFailure.SignatureUnverified,
                o.acceptDownload(d,trusted,installed,archive.copy(signatureVerified=verified),f))
            denied(OriginalEligibilityFailure.StaleOwner,o.acceptDownload(d,trusted,installed,archive,f))
            val fresh=owner(); val ready=accepted(fresh); val ff=file(ready.download.fileToken)
            val prior=allowed(fresh.prepareInstall(ready,trusted,installed,archive,ff))
            denied(OriginalEligibilityFailure.SignatureUnverified,
                fresh.prepareInstall(ready,trusted,installed,archive.copy(signatureVerified=verified),ff))
            assertFalse(fresh.consumeInstall(prior))
            assertTrue(fresh.consumeInstall(allowed(fresh.prepareInstall(ready,trusted,installed,archive,ff))))
        }
    }

    @Test fun freshInstallRechecksAllEvidenceAndInvalidatesPriorMarker() {
        val o=owner(); val ready=accepted(o); val f=file(ready.download.fileToken)
        val old=allowed(o.prepareInstall(ready,trusted,installed,archive,f))
        denied(OriginalEligibilityFailure.TrustUnavailable,o.prepareInstall(ready,null,installed,archive,f))
        assertFalse(o.consumeInstall(old))
        denied(OriginalEligibilityFailure.InstalledMismatch,
            o.prepareInstall(ready,trusted,installed.copy(versionName="1.0.8"),archive,f))
        denied(OriginalEligibilityFailure.FreshObservationChanged,
            o.prepareInstall(ready,trusted,installed.copy(versionCode=9L),archive,f))
        denied(OriginalEligibilityFailure.SignerMismatch,
            o.prepareInstall(ready,trusted,installed.copy(currentSigners=set(signerA)),archive,f))
        denied(OriginalEligibilityFailure.SignerMismatch,
            o.prepareInstall(ready,trusted,installed,archive.copy(currentSigners=set(signerA)),f))
        denied(OriginalEligibilityFailure.ArchiveMismatch,
            o.prepareInstall(ready,trusted,installed,archive.copy(versionName="1.0.11"),f))
        denied(OriginalEligibilityFailure.FreshObservationChanged,
            o.prepareInstall(ready,trusted,installed,archive.copy(versionCode=12L),f))
        denied(OriginalEligibilityFailure.FileMismatch,
            o.prepareInstall(ready,trusted,installed,archive,f.copy(sha256=checksumDigest)))
        denied(OriginalEligibilityFailure.FileMismatch,
            o.prepareInstall(ready,trusted,installed,archive,f.copy(token=OriginalFileToken())))
        val marker=allowed(o.prepareInstall(ready,trusted,installed,archive,f))
        assertTrue(o.consumeInstall(marker))
    }

    @Test fun newOfferAndLifecycleInvalidateForeignCopiedAndOldReferences() {
        val o=owner(); val a=offer(o)
        val copiedOffer=OriginalArchiveEligibilityOwner.Offer(a.check,a.localVersion)
        denied(OriginalEligibilityFailure.StaleOwner,o.beginDownload(copiedOffer,trusted,installed))
        val d=allowed(o.beginDownload(a,trusted,installed))
        val copiedDownload=OriginalArchiveEligibilityOwner.Download(d.offer,d.pin,d.installed,d.fileToken)
        denied(OriginalEligibilityFailure.StaleOwner,o.acceptDownload(copiedDownload,trusted,installed,archive,file(d.fileToken)))
        val b=offer(o) // same semantic metadata but a distinct current owner
        denied(OriginalEligibilityFailure.StaleOwner,o.acceptDownload(d,trusted,installed,archive,file(d.fileToken)))
        denied(OriginalEligibilityFailure.StaleOwner,o.beginDownload(a,trusted,installed))
        val next=allowed(o.beginDownload(b,trusted,installed))
        val f=file(next.fileToken)
        val ready=allowed(o.acceptDownload(next,trusted,installed,archive,f))
        val forged=OriginalArchiveEligibilityOwner.Accepted(ready.download,ready.archive,ready.file)
        denied(OriginalEligibilityFailure.StaleOwner,o.prepareInstall(forged,trusted,installed,archive,f))
        val marker=allowed(o.prepareInstall(ready,trusted,installed,archive,f))
        assertFalse(o.consumeInstall(OriginalArchiveEligibilityOwner.Install(ready)))
        // An old/recreated root or new check cannot consume the current old marker.
        o.invalidate()
        assertFalse(o.consumeInstall(marker))
        denied(OriginalEligibilityFailure.StaleOwner,o.prepareInstall(ready,trusted,installed,archive,f))
        val foreign=accepted(owner())
        denied(OriginalEligibilityFailure.StaleOwner,o.prepareInstall(foreign,trusted,installed,archive,file(foreign.download.fileToken)))
    }

    @Test fun exactCheckTicketCannotRepublishOrClobberNewCheck() {
        val o=owner()
        val a=allowed(o.beginCheck("1.0.7"))
        val b=allowed(o.beginCheck("1.0.7"))
        denied(OriginalEligibilityFailure.StaleOwner,o.publishOffer(a,check()))
        denied(OriginalEligibilityFailure.StaleOwner,o.publishOffer(OriginalArchiveEligibilityOwner.Check("1.0.7"),check()))
        val current=allowed(o.publishOffer(b,check()))
        denied(OriginalEligibilityFailure.StaleOwner,o.publishOffer(b,check()))
        val d=allowed(o.beginDownload(current,trusted,installed))
        o.invalidate()
        denied(OriginalEligibilityFailure.StaleOwner,o.acceptDownload(d,trusted,installed,archive,file(d.fileToken)))
    }

    @Test fun serializedOwnerGuardBeforeMutation() {
        var permitted=true
        val o=OriginalArchiveEligibilityOwner { check(permitted) }
        val ready=accepted(o); val f=file(ready.download.fileToken)
        val marker=allowed(o.prepareInstall(ready,trusted,installed,archive,f))
        permitted=false
        try { o.invalidate(); fail("Expected context guard") } catch (_: IllegalStateException) { }
        try { o.consumeInstall(marker); fail("Expected context guard") } catch (_: IllegalStateException) { }
        permitted=true
        assertTrue(o.consumeInstall(marker))
    }

    @Test fun commitConsentExactMainMarkerOnlyOnceAndInvalidatesBeforeClaim() {
        val o=owner();val ready=accepted(o);val f=file(ready.download.fileToken)
        val marker=allowed(o.prepareInstall(ready,trusted,installed,archive,f))
        assertNull(OriginalArchiveEligibilityOwner.CommitConsent.consume(o,OriginalArchiveEligibilityOwner.Install(ready)))
        val consent=checkNotNull(OriginalArchiveEligibilityOwner.CommitConsent.consume(o,marker))
        assertFalse(o.consumeInstall(marker))
        assertNull(OriginalArchiveEligibilityOwner.CommitConsent.consume(o,marker))
        val forged=OriginalArchiveEligibilityOwner.Accepted(ready.download,ready.archive,ready.file)
        assertFalse(consent.matchesLive(forged));assertFalse(consent.claim(forged))
        assertTrue(consent.matchesLive(ready));assertTrue(consent.matchesLive(ready)) // read-only, not consumed
        assertTrue(consent.claim(ready));assertFalse(consent.claim(ready));assertFalse(consent.matchesLive(ready))
        val next=allowed(o.prepareInstall(ready,trusted,installed,archive,f))
        val stale=checkNotNull(OriginalArchiveEligibilityOwner.CommitConsent.consume(o,next))
        o.invalidate()
        assertFalse(stale.matchesLive(ready));assertFalse(stale.claim(ready))
        val target=accepted(o);val tf=file(target.download.fileToken)
        val a=checkNotNull(OriginalArchiveEligibilityOwner.CommitConsent.consume(o,
            allowed(o.prepareInstall(target,trusted,installed,archive,tf))))
        val b=allowed(o.prepareInstall(target,trusted,installed,archive,tf))
        assertFalse(a.matchesLive(target));assertFalse(a.claim(target))
        assertTrue(checkNotNull(OriginalArchiveEligibilityOwner.CommitConsent.consume(o,b)).claim(target))
    }

    @Test fun delayedExactConsentRevocationDeniesNormalEffectWhileActualWorkerStillLive() {
        val o=owner();val ready=accepted(o);val f=file(ready.download.fileToken)
        val consent=checkNotNull(OriginalArchiveEligibilityOwner.CommitConsent.consume(o,
            allowed(o.prepareInstall(ready,trusted,installed,archive,f))))
        val main=Thread.currentThread()
        val queue=ConcurrentLinkedQueue<()->Unit>()
        val process=OriginalUpdateProcessSession({check(Thread.currentThread()===main)},{queue.add(it);true})
        val ticket=requireNotNull(process.acquire())
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Default)
        val entered=CountDownLatch(1);val release=CountDownLatch(1)
        val refused=AtomicBoolean(false);val normalEffects=AtomicInteger();val cleanupEffects=AtomicInteger()
        val workerReports=mutableListOf<OriginalUpdateProcessSession.Drained>()
        val binding=OriginalUpdateWorkerBinding {process.quarantineUnbound()}
        val handle=requireNotNull(process.launch(ticket,OriginalUpdateProcessSession.Kind.Operation,scope,{worker->
            try {
                binding.normal(worker,consent,ready) {
                    binding.checkpoint()
                    entered.countDown()
                    check(release.await(5,TimeUnit.SECONDS))
                    worker.checkpoint() // actual Worker not cancelled or retired
                    binding.checkpoint() // exact independently revoked C1
                    normalEffects.incrementAndGet()
                }
            } catch(_:CancellationException) {
                worker.checkpoint()
                refused.set(true)
                // Synthetic mandatory cleanup checkpoint remains independent.
                binding.cleanup(worker) {binding.checkpoint();cleanupEffects.incrementAndGet()}
            }
        },{workerReports.add(it)}))
        try {
            assertTrue(entered.await(5,TimeUnit.SECONDS))
            o.invalidate()
            assertFalse(consent.matchesLive(ready))
            assertTrue(handle.job.isActive)
            release.countDown()
            runBlocking {withTimeout(5000){handle.job.join()}}
            val deadline=System.nanoTime()+5_000_000_000L
            while(queue.isEmpty()&&System.nanoTime()<deadline)Thread.yield()
            requireNotNull(queue.poll()).invoke()
            assertEquals(OriginalUpdateProcessSession.Completion.Completed,workerReports.single().completion)
            assertTrue(refused.get());assertEquals(0,normalEffects.get());assertEquals(1,cleanupEffects.get())
        } finally {
            release.countDown();process.retire(ticket);scope.cancel()
        }
    }
}
