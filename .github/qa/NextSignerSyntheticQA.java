import java.io.*;
import java.lang.reflect.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

/** Synthetic fixtures only; never accepts a caller signing directory or credential. */
public final class NextSignerSyntheticQA {
    private record Result(int exit,String out) {}
    private static final int OUT_CAP=2_000_000;
    private static Path java, keytool, tools, build, source, scratch;
    private static String consoleHostPin;
    private static int witnessedConsoleHosts;
    private static final class Refuse extends Exception {
        final String marker;
        Refuse(String marker) { this.marker=marker; }
    }
    private static void check(boolean pass,String marker) throws Refuse {
        if(!pass) throw new Refuse(marker);
    }
    private static void mark(String name) { System.out.println("QA_LOCAL_SIGNER_"+name+"=PASS"); }
    private static String sha(Path path) throws Exception {
        MessageDigest d=MessageDigest.getInstance("SHA-256");
        try(InputStream in=Files.newInputStream(path)) {
            byte[] b=new byte[32768];
            for(int n;(n=in.read(b))!=-1;) d.update(b,0,n);
        }
        return HexFormat.of().formatHex(d.digest());
    }
    // Only known direct synthetic children. A wrapper timeout is a failure,
    // never acceptance. Any still-visible descendant is terminated only by its
    // captured exact handle and start instant; no executable-name killing.
    private static Result child(List<String> cmd,Path cwd,int seconds) throws Exception {
        Process p=new ProcessBuilder(cmd).directory(cwd.toFile()).redirectErrorStream(true).start();
        ExecutorService ex=Executors.newSingleThreadExecutor(r->{Thread t=new Thread(r);t.setDaemon(true);return t;});
        Future<byte[]> read=ex.submit(()->p.getInputStream().readNBytes(OUT_CAP+1));
        try {
            p.getOutputStream().close();
            if(!p.waitFor(seconds,TimeUnit.SECONDS)) {
                for(ProcessHandle h:p.toHandle().descendants().toList()) {
                    Optional<Instant> started=h.info().startInstant();
                    if(h.isAlive() && started.isPresent() && h.info().startInstant().equals(started))
                        h.destroyForcibly();
                }
                p.destroyForcibly(); p.waitFor(5,TimeUnit.SECONDS);
                throw new Refuse("WRAPPER_TIMEOUT");
            }
            byte[] b=read.get(10,TimeUnit.SECONDS);
            check(b.length<=OUT_CAP,"WRAPPER_CAPTURE_CAP");
            return new Result(p.exitValue(),new String(b,StandardCharsets.UTF_8));
        } finally { ex.shutdownNow(); }
    }
    private static void done(Result r,String failure) throws Exception { check(r.exit==0,failure); }
    private static List<String> cmd(Path tool,String...args) {
        List<String> c=new ArrayList<>(List.of(tool.toString())); c.addAll(List.of(args)); return c;
    }
    private record Fixture(String mode,Path root,Path work,Path unsigned,String cert,String digest,long bytes) {}
    private static Fixture fixture(String mode,String pkg,String version,int code) throws Exception {
        Path root=Files.createDirectory(scratch.resolve(mode+"-owner"));
        Path kd=Files.createDirectory(root.resolve("keystore"));
        Path work=Files.createDirectory(scratch.resolve(mode+"-work"));
        Path jks=kd.resolve("release.jks"), cert=kd.resolve("certificate.der");
        String storePass="Store"+UUID.randomUUID().toString().replace("-","");
        String keyPass="Key"+UUID.randomUUID().toString().replace("-","");
        check(!storePass.equals(keyPass),"DUMMY_PASSWORD_DISTINCT");
        // These are newly generated throwaway credentials, not real signing
        // material. Keytool runs only in this synthetic private temp directory.
        done(child(cmd(keytool,"-genkeypair","-storetype","JKS","-keystore",jks.toString(),
                "-alias","synthetic","-storepass",storePass,"-keypass",keyPass,
                "-dname","CN=Synthetic Next QA","-keyalg","RSA","-keysize","2048","-validity","2","-noprompt"),
                kd,45),"DUMMY_KEY_CREATE");
        done(child(cmd(keytool,"-exportcert","-keystore",jks.toString(),"-storetype","JKS",
                "-alias","synthetic","-storepass",storePass,"-file",cert.toString()),kd,30),"DUMMY_CERT");
        String certSha=sha(cert);
        Files.delete(cert);
        Properties props=new Properties();
        props.setProperty("storeFile",mode.equals("inventory")?"keystore/release.jks":"release.jks");
        props.setProperty("storePassword",storePass);
        props.setProperty("keyAlias","synthetic");
        props.setProperty("keyPassword",keyPass);
        try(OutputStream out=Files.newOutputStream(kd.resolve("keystore.properties"),StandardOpenOption.CREATE_NEW)) {
            props.store(out,"Synthetic only");
        } finally { props.clear(); }
        // No actual app code or data. Tiny manifest with the exact Next identity.
        Path xml=work.resolve("AndroidManifest.xml"), raw=work.resolve("raw.apk"), aligned=work.resolve("unsigned.apk");
        Files.writeString(xml,"<manifest xmlns:android=\"http://schemas.android.com/apk/res/android\" package=\""+
                pkg+"\" android:versionCode=\""+code+"\" android:versionName=\""+version+
                "\"><uses-sdk android:minSdkVersion=\"24\" android:targetSdkVersion=\"34\"/>"+
                "<application android:label=\"Synthetic QA\" android:debuggable=\"false\"/></manifest>",
                StandardCharsets.UTF_8,StandardOpenOption.CREATE_NEW);
        Path android=tools.getParent().getParent().resolve("platforms/android-34/android.jar");
        check(Files.isRegularFile(android),"SDK34_PLATFORM");
        done(child(cmd(tools.resolve("aapt.exe"),"package","-f","-M",xml.toString(),
                "-I",android.toString(),"-F",raw.toString()),work,45),"SYNTHETIC_AAPT");
        done(child(cmd(tools.resolve("zipalign.exe"),"-f","4",raw.toString(),aligned.toString()),work,30),"SYNTHETIC_ALIGN");
        Files.delete(raw);
        Files.delete(xml);
        return new Fixture(mode,root,work,aligned,certSha,sha(aligned),Files.size(aligned));
    }
    private static List<String> helper(Fixture f,Path input,Path output,String digest,long bytes,String cert,Path owner) throws Exception {
        Path jdk=java.getParent().getParent();
        return List.of(java.toString(),"-cp",build.toString(),"NextLocalSigner",
                f.mode,source.toString(),owner.toString(),f.work.toString(),input.toString(),output.toString(),
                digest,Long.toString(bytes),cert,tools.toString(),jdk.toString(),
                sha(java),sha(tools.resolve("lib/apksigner.jar")),sha(tools.resolve("aapt.exe")),sha(tools.resolve("zipalign.exe")),consoleHostPin);
    }
    private static void expectHold(Fixture f,Path input,Path output,String digest,long bytes,String cert,
                                   Path owner,Set<String> statuses,String phase) throws Exception {
        Result r=child(helper(f,input,output,digest,bytes,cert,owner),f.work,125);
        Hold h=parseHold(r);
        check(h!=null && statuses.contains("HOLD "+h.status) && h.phase.equals(phase)
                && negativeCleanup(h),"EXPECTED_HOLD");
        check(!Files.exists(output,LinkOption.NOFOLLOW_LINKS),"HOLD_OUTPUT_PRESENT");
    }
    private static final Set<String> HELPER_HOLDS=Set.of(
        "INVALID_MODE", "INVALID_LOCAL_PATH", "SYMLINK_REFUSED", "EXPECTED_DIRECTORY",
        "EXPECTED_FILE", "APK_SIZE", "APK_CHANGED", "CHILD_IDENTITY_UNCERTAIN",
        "SYSTEMROOT_MISSING", "UNEXPECTED_CHILD_DESCENDANT", "CHILD_TIMEOUT", "BADGING_FAILED",
        "APK_IDENTITY", "APK_SDK", "APK_DEBUGGABLE", "APK_ALIGNMENT",
        "ZIP_BOUNDS", "ZIP64_OR_BOUND", "ZIP_EXTRA", "ZIP64_OR_EXTRA",
        "ZIP_NAME", "ZIP_V1_MATERIAL", "ZIP_EOCD_AMBIGUOUS", "ZIP_EOCD",
        "ZIP_CENTRAL", "ZIP_APK_SIG_BLOCK", "ZIP_FLAGS_METHOD", "ZIP_DUPLICATE_NAME",
        "ZIP_CASE_COLLISION", "ZIP_INFLATED_BOUND", "ZIP_CENTRAL_SPAN", "ZIP_LOCAL_SPAN",
        "ZIP_LOCAL_HEADER", "ZIP_LOCAL_DATA", "ZIP_DESCRIPTOR", "ZIP_ENTRY_COUNT",
        "ZIP_ENTRY_METADATA", "ZIP_DEFLATE", "ZIP_INFLATE_BOUND", "ZIP_DEFLATE_TRAILING",
        "ZIP_CRC", "UNSIGNED_PROOF", "SIGNED_CERT_OR_SCHEME", "INVALID_PROPERTIES",
        "INVALID_INVOCATION", "INVALID_PIN", "ROOTS_NOT_SEPARATE", "INVALID_OUTPUT_OR_INPUT",
        "TOOL_VERSION", "TOOL_ROOT_OVERLAP", "TOOL_ESCAPE", "JDK_MISMATCH",
        "TOOL_DIGEST", "INPUT_DIGEST", "INPUT_CHANGED", "KEY_DIRECTORY_ESCAPE",
        "PROPERTIES_ESCAPE", "KEYSTORE_ESCAPE", "PASSWORD_INPUT_LIMIT", "SIGN_FAILED",
        "OUTPUT_ESCAPE", "OUTPUT_EXISTS", "OUTPUT_CHANGED", "LOCAL_SIGNER_ERROR",
        "CHILD_CLEANUP_UNCONFIRMED", "CONSOLE_HOST_PIN", "CONSOLE_HOST_RESIDUAL", "SCRATCH_UNSAFE", "SCRATCH_UNKNOWN", "SCRATCH_CLEANUP_FAILED");
    private static final Set<String> HELPER_PHASES=Set.of("INVOCATION", "PATHS", "TOOL_PINS", "INPUT_PIN", "ZIP_STRUCTURE", "PRE_IDENTITY", "PRE_ALIGNMENT", "PRE_UNSIGNED", "OWNER_CONFIG", "SIGN", "POST_IDENTITY", "POST_ALIGNMENT", "POST_VERIFY", "OUTPUT", "SCRATCH_CLEANUP");
    private static final Set<String> CLEANUP_STATUSES=Set.of("NOT_CREATED","REMOVED","PRESERVED_UNKNOWN",
            "PRESERVED_UNSAFE","UNCONFIRMED_CHILD","DELETE_FAILED");
    private static final Set<String> SCRATCH_SHAPES=Set.of("NOT_INSPECTED","EMPTY","TEMP_ONLY","KNOWN_JVM_ONLY",
            "TEMP_AND_KNOWN_JVM","OTHER","OTHER_FILE","OTHER_DIRECTORY","PERF_NAME_OTHER","JVM_ENTRY_UNOWNED","UNSAFE");
    private record Hold(String status,String phase,String cleanup,String shape) {}
    private static Hold parseHold(Result r) {
        List<String> lines=r.out.strip().lines().toList();
        if(r.exit!=2 || lines.size()!=4 || !lines.get(0).startsWith("HOLD ")
                || !lines.get(1).startsWith("HOLD_PHASE ")
                || !lines.get(2).startsWith("CLEANUP_STATUS ")
                || !lines.get(3).startsWith("SCRATCH_SHAPE ")) return null;
        String status=lines.get(0).substring(5),phase=lines.get(1).substring(11);
        String clean=lines.get(2).substring(15),shape=lines.get(3).substring(14);
        return HELPER_HOLDS.contains(status) && HELPER_PHASES.contains(phase)
                && CLEANUP_STATUSES.contains(clean) && SCRATCH_SHAPES.contains(shape)
                ? new Hold(status,phase,clean,shape) : null;
    }
    private static boolean negativeCleanup(Hold h) {
        if(h.phase.equals("PATHS") || h.phase.equals("INPUT_PIN"))
            return h.cleanup.equals("NOT_CREATED") && h.shape.equals("NOT_INSPECTED");
        return h.cleanup.equals("REMOVED") &&
                Set.of("EMPTY","TEMP_ONLY","KNOWN_JVM_ONLY","TEMP_AND_KNOWN_JVM").contains(h.shape);
    }
    private static void reportPositiveHold(Fixture f,Result r) {
        Hold h=parseHold(r);
        String fixed=h==null?"UNCLASSIFIED":h.status;
        String phase=h==null?"UNCLASSIFIED":h.phase;
        System.out.println("QA_LOCAL_SIGNER_HELPER_HOLD="+f.mode.toUpperCase(Locale.ROOT)+"_"+fixed);
        System.out.println("QA_LOCAL_SIGNER_HELPER_PHASE="+f.mode.toUpperCase(Locale.ROOT)+"_"+phase);
        System.out.println("QA_LOCAL_SIGNER_HELPER_CLEANUP="+f.mode.toUpperCase(Locale.ROOT)+"_"+(h==null?"UNCLASSIFIED":h.cleanup));
        System.out.println("QA_LOCAL_SIGNER_HELPER_SCRATCH_SHAPE="+f.mode.toUpperCase(Locale.ROOT)+"_"+(h==null?"UNCLASSIFIED":h.shape));
    }
    private static Path positive(Fixture f) throws Exception {
        Path out=f.work.resolve("signed.apk");
        Result r=child(helper(f,f.unsigned,out,f.digest,f.bytes,f.cert,f.root),f.work,125);
        if(r.exit!=0) {
            reportPositiveHold(f,r);
            throw new Refuse("POSITIVE_RECEIPT");
        }
        check(Files.isRegularFile(out),"POSITIVE_OUTPUT_MISSING");
        String receiptPrefix="SIGNED_VERIFIED SHA256="+sha(out)+" BYTES="+Files.size(out)+" CONSOLE_HOST_DRAINED=";
        String receipt=r.out.strip();
        check(receipt.startsWith(receiptPrefix),"POSITIVE_RECEIPT");
        String suffix=receipt.substring(receiptPrefix.length());
        check(suffix.matches("[0-7] CLEANUP_STATUS=REMOVED SCRATCH_SHAPE=(EMPTY|KNOWN_JVM_ONLY)"),
                "POSITIVE_RECEIPT");
        witnessedConsoleHosts+=Integer.parseInt(suffix.substring(0,1));
        String shape=suffix.substring(suffix.lastIndexOf('=')+1);
        System.out.println("QA_LOCAL_SIGNER_HELPER_CLEANUP="+f.mode.toUpperCase(Locale.ROOT)+"_REMOVED");
        System.out.println("QA_LOCAL_SIGNER_HELPER_SCRATCH_SHAPE="+f.mode.toUpperCase(Locale.ROOT)+"_"+shape);
        check(f.digest.equals(sha(f.unsigned)) && f.bytes==Files.size(f.unsigned),"INPUT_IMMUTABLE");
        Result v=child(cmd(java,"-jar",tools.resolve("lib/apksigner.jar").toString(),"verify",
                "--min-sdk-version","24","--verbose","--print-certs",out.toString()),f.work,30);
        check(v.exit==0 && v.out.lines().anyMatch(x->x.equals("Number of signers: 1"))
                && v.out.lines().anyMatch(x->x.equals("Verified using v2 scheme (APK Signature Scheme v2): true"))
                && v.out.lines().anyMatch(x->x.equalsIgnoreCase("Signer #1 certificate SHA-256 digest: "+f.cert)),
                "INDEPENDENT_CERT");
        mark(f.mode.toUpperCase(Locale.ROOT)+"_SYNTHETIC_SIGNED");
        return out;
    }
    private static Path corruptCentral(Fixture f) throws Exception {
        byte[] b=Files.readAllBytes(f.unsigned);
        int e=b.length-22; // synthetic fixture is generated without ZIP comment
        check((b[e]&255)==0x50 && (b[e+1]&255)==0x4b && (b[e+2]&255)==5 && (b[e+3]&255)==6
                && b[e+20]==0 && b[e+21]==0,"SYNTHETIC_EOCD");
        int cd=(b[e+16]&255)|((b[e+17]&255)<<8)|((b[e+18]&255)<<16)|((b[e+19]&255)<<24);
        check(cd>=0 && cd+46<e,"SYNTHETIC_CENTRAL");
        b[cd+16]^=1; // alter central CRC, exact changed input hash is supplied
        return Files.write(f.work.resolve("malformed.apk"),b,StandardOpenOption.CREATE_NEW);
    }
    private static void negative(Fixture f,Fixture other,Path signed) throws Exception {
        Path out=f.work.resolve("must-not-exist.apk");
        expectHold(f,signed,out,sha(signed),Files.size(signed),f.cert,f.root,Set.of("HOLD ZIP_APK_SIG_BLOCK"),"ZIP_STRUCTURE");
        mark("PRESIGNED_REFUSED");
        expectHold(f,f.unsigned,out,f.digest,f.bytes,other.cert,f.root,Set.of("HOLD SIGNED_CERT_OR_SCHEME"),"POST_VERIFY");
        mark("WRONG_CERT_REFUSED");
        String wrong=(f.digest.startsWith("0")?"1":"0")+f.digest.substring(1);
        expectHold(f,f.unsigned,out,wrong,f.bytes,f.cert,f.root,Set.of("HOLD INPUT_DIGEST"),"INPUT_PIN");
        mark("WRONG_DIGEST_REFUSED");
        expectHold(f,f.unsigned,out,f.digest,f.bytes,f.cert,f.work,Set.of("HOLD ROOTS_NOT_SEPARATE"),"PATHS");
        mark("ROOT_OVERLAP_REFUSED");
        // Only synthetic property bytes; restore exact original content.
        Path propertyFile=f.root.resolve("keystore/keystore.properties");
        byte[] originalProperties=Files.readAllBytes(propertyFile);
        try {
            Properties escaped=new Properties();
            try(InputStream in=new ByteArrayInputStream(originalProperties)) { escaped.load(in); }
            escaped.setProperty("storeFile",other.root.resolve("keystore/release.jks").toString());
            try(OutputStream propOut=Files.newOutputStream(propertyFile,StandardOpenOption.TRUNCATE_EXISTING)) {
                escaped.store(propOut,"Synthetic escape test");
            } finally { escaped.clear(); }
            expectHold(f,f.unsigned,out,f.digest,f.bytes,f.cert,f.root,Set.of("HOLD KEYSTORE_ESCAPE"),"OWNER_CONFIG");
        } finally {
            Files.write(propertyFile,originalProperties,StandardOpenOption.TRUNCATE_EXISTING);
            Arrays.fill(originalProperties,(byte)0);
        }
        mark("KEYSTORE_ESCAPE_REFUSED");
        Path wrongPackage=Files.copy(other.unsigned,f.work.resolve("wrong-package.apk"));
        expectHold(f,wrongPackage,out,sha(wrongPackage),Files.size(wrongPackage),f.cert,f.root,Set.of("HOLD APK_IDENTITY"),"PRE_IDENTITY");
        mark("WRONG_PACKAGE_REFUSED");
        Files.writeString(out,"synthetic existing output",StandardOpenOption.CREATE_NEW);
        String original=sha(out);
        Result exists=child(helper(f,f.unsigned,out,f.digest,f.bytes,f.cert,f.root),f.work,125);
        Hold existsHold=parseHold(exists);
        check(existsHold!=null && existsHold.status.equals("INVALID_OUTPUT_OR_INPUT") && existsHold.phase.equals("PATHS") && negativeCleanup(existsHold)
                && sha(out).equals(original),"OVERWRITE_REFUSED");
        Files.delete(out);
        mark("OUTPUT_EXISTS_REFUSED");
        Path malformed=corruptCentral(f);
        expectHold(f,malformed,out,sha(malformed),Files.size(malformed),f.cert,f.root,
                Set.of("HOLD ZIP_LOCAL_DATA","HOLD ZIP_LOCAL_HEADER","HOLD ZIP_DESCRIPTOR"),"ZIP_STRUCTURE");
        mark("MALFORMED_ZIP_REFUSED");
        check(!Files.exists(out) && sha(f.unsigned).equals(f.digest),"NEGATIVE_INVARIANTS");
    }
    // Probe children are synthetic and use exact direct Java invocation. Only
    // the helper private run() is exercised; no credential/signing input.
    public static final class Probe {
        public static void main(String[] args) throws Exception {
            Path work=Path.of(args[1]);
            ProcessHandle here=ProcessHandle.current();
            if(!args[0].equals("leaf")) Files.writeString(work.resolve(args[0]+".pid"),
                    here.pid()+"\n"+here.info().startInstant().orElseThrow()+"\n",StandardOpenOption.CREATE_NEW);
            switch(args[0]) {
                case "quick" -> System.out.print("synthetic private probe");
                case "overflow" -> { byte[] b=new byte[8192]; Arrays.fill(b,(byte)'X');
                    for(int i=0;i<128;i++) System.out.write(b);
                    System.out.write('X'); System.out.flush();
                }
                case "desc" -> {
                    Path j=Path.of(System.getProperty("java.home"),"bin","java.exe");
                    Process leaf=new ProcessBuilder(j.toString(),"-cp",args[2],"NextSignerSyntheticQA$Probe",
                            "leaf",work.toString(),args[2]).inheritIO().start();
                    Files.writeString(work.resolve("leaf.pid"),leaf.pid()+"\n"+
                            leaf.toHandle().info().startInstant().orElseThrow()+"\n",StandardOpenOption.CREATE_NEW);
                    Thread.sleep(120000);
                }
                case "leaf","timeout" -> Thread.sleep(120000);
                default -> System.exit(7);
            }
        }
    }
    private static void gone(Path p) throws Exception {
        List<String> lines=Files.readAllLines(p);
        check(lines.size()==2,"PROBE_PID_RECEIPT");
        long pid=Long.parseLong(lines.get(0));
        Instant start=Instant.parse(lines.get(1));
        Optional<ProcessHandle> h=ProcessHandle.of(pid);
        // A reused PID is not killed or treated as the original child.
        check(h.isEmpty() || !h.get().isAlive()
                || h.get().info().startInstant().filter(start::equals).isEmpty()
                    && h.get().info().startInstant().isPresent(),"PROBE_RESIDUAL");
    }
    private static Throwable invokeRun(Method m,String mode,Path work,boolean capture) throws Exception {
        try {
            m.invoke(null,List.of(java.toString(),"-cp",build.toString(),"NextSignerSyntheticQA$Probe",
                    mode,work.toString(),build.toString()),work,null,capture);
            return null;
        } catch(InvocationTargetException e) { return e.getCause(); }
    }
    private static String status(Throwable t) throws Exception {
        if(t==null || !t.getClass().getSimpleName().equals("Stop")) return "";
        Field field=t.getClass().getDeclaredField("status");
        field.setAccessible(true);
        return (String)field.get(t);
    }
    private static void processControls() throws Exception {
        Path work=Files.createDirectory(scratch.resolve("process-probes"));
        Method run=NextLocalSigner.class.getDeclaredMethod("run",List.class,Path.class,byte[].class,boolean.class);
        run.setAccessible(true);
        check(invokeRun(run,"quick",work,false)==null,"DISCARD_CHILD_OUTPUT");
        gone(work.resolve("quick.pid"));
        mark("DISCARD_CHILD_OUTPUT");
        Throwable cap=invokeRun(run,"overflow",work,true);
        check(cap instanceof ExecutionException && cap.getCause() instanceof IOException,"CHILD_CAPTURE_CAP");
        gone(work.resolve("overflow.pid"));
        mark("CHILD_CAPTURE_CAP");
        Throwable descendant=invokeRun(run,"desc",work,true);
        check(status(descendant).equals("UNEXPECTED_CHILD_DESCENDANT"),"DESCENDANT_ADMISSION");
        gone(work.resolve("desc.pid"));
        gone(work.resolve("leaf.pid"));
        mark("OWNED_DESCENDANT_GONE");
        Throwable timeout=invokeRun(run,"timeout",work,true);
        check(status(timeout).equals("CHILD_TIMEOUT"),"TIMEOUT_ADMISSION");
        gone(work.resolve("timeout.pid"));
        mark("OWNED_TIMEOUT_GONE");
    }
    // Pure synthetic ZIP controls (no signing key or APK identity inference).
    // Same exact production preflight method, explicit case-pair examples.
    private static Path zipPair(Path out,String first,String second) throws Exception {
        try(var zip=new java.util.zip.ZipOutputStream(Files.newOutputStream(out,StandardOpenOption.CREATE_NEW))) {
            for(String name:List.of(first,second)) {
                zip.putNextEntry(new java.util.zip.ZipEntry(name));
                zip.write(new byte[]{1,2,3,4});
                zip.closeEntry();
            }
        }
        return out;
    }
    private static String zipStatus(Method method,Path path) throws Exception {
        try { method.invoke(null,path); return "PASS"; }
        catch(InvocationTargetException e) { return status(e.getCause()); }
    }
    private static void caseZipControls() throws Exception {
        Path work=Files.createDirectory(scratch.resolve("zip-case-controls"));
        Method gate=NextLocalSigner.class.getDeclaredMethod("unsignedZip",Path.class);
        gate.setAccessible(true);
        Path pair=zipPair(work.resolve("resource-case.zip"),"res/9N.9.png","res/9n.9.png");
        check(zipStatus(gate,pair).equals("PASS"),"RES_CASE_PAIR");
        mark("RES_CASE_PAIR");
        byte[] data=Files.readAllBytes(pair);
        byte[] from="res/9n.9.png".getBytes(StandardCharsets.US_ASCII);
        byte[] to="res/9N.9.png".getBytes(StandardCharsets.US_ASCII);
        int seen=0;
        for(int i=0;i<=data.length-from.length;i++) {
            boolean same=true;
            for(int j=0;j<from.length;j++) if(data[i+j]!=from[j]) { same=false; break; }
            if(same) { System.arraycopy(to,0,data,i,to.length); seen++; i+=from.length-1; }
        }
        check(seen==2,"EXACT_DUPLICATE_FIXTURE"); // local and directory names only
        Path duplicate=Files.write(work.resolve("exact-duplicate.zip"),data,StandardOpenOption.CREATE_NEW);
        check(zipStatus(gate,duplicate).equals("ZIP_DUPLICATE_NAME"),"EXACT_DUPLICATE");
        mark("EXACT_DUPLICATE_REFUSED");
        Path outside=zipPair(work.resolve("outside-case.zip"),"assets/QZ.xml","assets/qz.xml");
        check(zipStatus(gate,outside).equals("ZIP_CASE_COLLISION"),"OUTSIDE_CASE");
        mark("OUTSIDE_CASE_REFUSED");
        Path mixed=zipPair(work.resolve("mixed-case-prefix.zip"),"res/QZ.xml","RES/qz.xml");
        check(zipStatus(gate,mixed).equals("ZIP_CASE_COLLISION"),"MIXED_CASE_PREFIX");
        mark("MIXED_CASE_PREFIX_REFUSED");
    }
    // Exact helper cleanup on synthetic owned scratch, including an actual
    // exited direct Java leader's PID in the known current-user perfdata dir.
    private static Path ownedPath(Object owned) throws Exception {
        Method m=owned.getClass().getDeclaredMethod("path");
        m.setAccessible(true);
        return (Path)m.invoke(owned);
    }
    private static String cleanResult(Method clean,Object owned) throws Exception {
        Object receipt=clean.invoke(null,owned);
        Method status=receipt.getClass().getDeclaredMethod("status");
        Method shape=receipt.getClass().getDeclaredMethod("shape");
        status.setAccessible(true); shape.setAccessible(true);
        return status.invoke(receipt).toString()+"_"+shape.invoke(receipt).toString();
    }
    private static void cleanupControls() throws Exception {
        Path work=Files.createDirectory(scratch.resolve("cleanup-controls"));
        Method create=NextLocalSigner.class.getDeclaredMethod("newScratch",Path.class);
        create.setAccessible(true);
        Object empty=create.invoke(null,work);
        Method clean=NextLocalSigner.class.getDeclaredMethod("cleanScratch",empty.getClass());
        clean.setAccessible(true);
        Path emptyPath=ownedPath(empty);
        check(cleanResult(clean,empty).equals("REMOVED_EMPTY") && !Files.exists(emptyPath),"CLEANUP_EMPTY");
        mark("CLEANUP_EMPTY");

        Path probeDir=Files.createDirectory(work.resolve("probe"));
        Method run=NextLocalSigner.class.getDeclaredMethod("run",List.class,Path.class,byte[].class,boolean.class);
        run.setAccessible(true);
        check(invokeRun(run,"quick",probeDir,false)==null,"CLEANUP_PROBE");
        gone(probeDir.resolve("quick.pid"));
        String pid=Files.readAllLines(probeDir.resolve("quick.pid")).get(0);
        check(pid.matches("[0-9]{1,20}"),"CLEANUP_PID");
        String user=System.getProperty("user.name","");
        check(user.matches("[A-Za-z0-9_.-]{1,100}"),"CLEANUP_USER");
        Object known=create.invoke(null,work);
        Path knownPath=ownedPath(known);
        Path perf=Files.createDirectory(knownPath.resolve("hsperfdata_"+user));
        Files.write(perf.resolve(pid),new byte[]{1,2,3},StandardOpenOption.CREATE_NEW);
        Files.write(knownPath.resolve("signed.apk"),new byte[]{4,5},StandardOpenOption.CREATE_NEW);
        check(cleanResult(clean,known).equals("REMOVED_TEMP_AND_KNOWN_JVM") && !Files.exists(knownPath),
                "CLEANUP_KNOWN");
        mark("CLEANUP_KNOWN_JVM");

        Object unknown=create.invoke(null,work);
        Path unknownPath=ownedPath(unknown);
        Path unknownFile=Files.write(unknownPath.resolve("unrecognized.bin"),new byte[]{6,7},StandardOpenOption.CREATE_NEW);
        String unknownHash=sha(unknownFile);
        check(cleanResult(clean,unknown).equals("PRESERVED_UNKNOWN_OTHER_FILE")
                && Files.isDirectory(unknownPath) && sha(unknownFile).equals(unknownHash),"CLEANUP_UNKNOWN");
        mark("CLEANUP_UNKNOWN_PRESERVED");
        // Remove only these two exact synthetic fixture-owned objects.
        Files.delete(unknownFile); Files.delete(unknownPath);

        Object unowned=create.invoke(null,work);
        Path unownedPath=ownedPath(unowned);
        Path unownedPerf=Files.createDirectory(unownedPath.resolve("hsperfdata_"+user));
        Path unownedFile=Files.write(unownedPerf.resolve("not-a-pid"),new byte[]{8,9},StandardOpenOption.CREATE_NEW);
        String unownedHash=sha(unownedFile);
        check(cleanResult(clean,unowned).equals("PRESERVED_UNKNOWN_JVM_ENTRY_UNOWNED")
                && sha(unownedFile).equals(unownedHash),"CLEANUP_UNOWNED");
        mark("CLEANUP_UNOWNED_PID_PRESERVED");
        Files.delete(unownedFile); Files.delete(unownedPerf); Files.delete(unownedPath);
    }
    public static void main(String[] args) {
        try {
            check(args.length==5,"FIXTURE_INVOCATION");
            consoleHostPin=args[4];
            check(consoleHostPin.matches("[a-fA-F0-9]{64}"),"FIXTURE_HOST_PIN");
            source=Path.of(args[0]).toRealPath();
            scratch=Path.of(args[1]).toRealPath();
            tools=Path.of(args[2]).toRealPath();
            build=Path.of(args[3]).toRealPath();
            java=Path.of(System.getProperty("java.home"),"bin","java.exe").toRealPath();
            keytool=java.getParent().resolve("keytool.exe").toRealPath();
            check(scratch.getFileName().toString().startsWith("next-signer-synthetic-")
                    && !scratch.startsWith(source) && Files.isDirectory(build),"FIXTURE_SCOPE");
            Method configure=NextLocalSigner.class.getDeclaredMethod("configureConsoleHost",String.class);
            configure.setAccessible(true);
            configure.invoke(null,consoleHostPin);
            caseZipControls();
            cleanupControls();
            Fixture inventory=fixture("inventory","cn.levanll.inventory.next","1.4.1",7);
            Fixture stove=fixture("stove","cn.levanll.stoveside.next","1.0.8",9);
            check(!inventory.cert.equals(stove.cert),"DISTINCT_DUMMY_CERTS");
            Path invSigned=positive(inventory); positive(stove);
            check(witnessedConsoleHosts>0,"HOST_DRAIN_NOT_WITNESSED");
            mark("WINDOWS_HOST_DRAIN");
            negative(inventory,stove,invSigned);
            processControls();
            System.out.println("QA_LOCAL_SIGNER_SYNTHETIC_ONLY=PASS");
        } catch(Refuse e) {
            System.out.println("QA_LOCAL_SIGNER_HOLD="+e.marker); System.exit(2);
        } catch(Exception e) {
            System.out.println("QA_LOCAL_SIGNER_HOLD=FIXTURE_ERROR"); System.exit(2);
        }
    }
}
