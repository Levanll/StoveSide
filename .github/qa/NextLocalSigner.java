import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Pattern;

/**
 * Local Windows-only Next signer. The operator must supply approved, private local
 * paths and a previously approved public signer pin. Never run with ambient or
 * unspecified signing configuration. This is not a release or upload tool.
 */
public final class NextLocalSigner {
    private static final int MAX_CAPTURE = 1_048_576;
    private static final long MAX_APK = 128L * 1024 * 1024;
    private static final long TIMEOUT_SECONDS = 90;
    private enum Phase { INVOCATION, PATHS, TOOL_PINS, INPUT_PIN, ZIP_STRUCTURE, PRE_IDENTITY,
        PRE_ALIGNMENT, PRE_UNSIGNED, OWNER_CONFIG, SIGN, POST_IDENTITY, POST_ALIGNMENT,
        POST_VERIFY, OUTPUT, SCRATCH_CLEANUP }
    private static Phase phase = Phase.INVOCATION;
    private static Path approvedConsoleHost;
    private static String consoleHostPin;
    private static int consoleHostsDrained;
    private static boolean activeTool;
    private static final Set<Long> exitedOwnedLeaders = new HashSet<>();
    private enum ScratchShape { NOT_INSPECTED, EMPTY, TEMP_ONLY, KNOWN_JVM_ONLY, TEMP_AND_KNOWN_JVM, OTHER, OTHER_FILE, OTHER_DIRECTORY, PERF_NAME_OTHER, JVM_ENTRY_UNOWNED, UNSAFE }
    private enum CleanupStatus { NOT_CREATED, REMOVED, PRESERVED_UNKNOWN, PRESERVED_UNSAFE, UNCONFIRMED_CHILD, DELETE_FAILED }
    private record Cleanup(CleanupStatus status, ScratchShape shape) {}
    private static Cleanup cleanup = new Cleanup(CleanupStatus.NOT_CREATED,ScratchShape.NOT_INSPECTED);
    private record Profile(String pkg, String version, int code, boolean inventory) {}
    private record Result(int exit, String text) {}
    private record Finger(long bytes, String sha) {}
    private static final class Stop extends Exception {
        private final String status;
        Stop(String status) { this.status = status; }
    }
    private static void need(boolean ok, String status) throws Stop {
        if (!ok) throw new Stop(status);
    }
    private static Profile profile(String mode) throws Stop {
        return switch (mode) {
            case "inventory" -> new Profile("cn.levanll.inventory.next", "1.4.1", 7, true);
            case "stove" -> new Profile("cn.levanll.stoveside.next", "1.0.8", 9, false);
            default -> throw new Stop("INVALID_MODE");
        };
    }
    // Explicit local drive path, not UNC or a relative path. Actual canonical file
    // containment is separately checked after resolving each existing path.
    // Last-component symbolic links are rejected, but this is not proof that all
    // in-root junctions or ancestor links are absent; approve canonical roots.
    private static Path local(String path) throws Stop {
        need(path.matches("^[A-Za-z]:[\\\\/].+"), "INVALID_LOCAL_PATH");
        Path p = Path.of(path);
        need(p.isAbsolute(), "INVALID_LOCAL_PATH");
        return p;
    }
    private static Path real(Path p) throws IOException, Stop {
        Path q = p.toRealPath();
        need(q.toString().matches("^[A-Za-z]:[\\\\/].+"), "INVALID_LOCAL_PATH");
        need(!Files.isSymbolicLink(p), "SYMLINK_REFUSED");
        return q;
    }
    private static Path dir(String arg) throws IOException, Stop {
        Path p = real(local(arg));
        need(Files.isDirectory(p), "EXPECTED_DIRECTORY");
        return p;
    }
    private static Path file(Path arg) throws IOException, Stop {
        Path p = real(arg);
        need(Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS), "EXPECTED_FILE");
        return p;
    }
    private static boolean below(Path child, Path root) {
        return child.startsWith(root) && !child.equals(root);
    }
    private static boolean separate(Path a, Path b) {
        return !a.startsWith(b) && !b.startsWith(a);
    }
    private static boolean hash(String value) { return value.matches("[a-fA-F0-9]{64}"); }
    private static Finger fingerprint(Path file) throws Exception {
        long size = Files.size(file);
        need(size > 0 && size <= MAX_APK, "APK_SIZE");
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] buf = new byte[65536];
        long read = 0;
        try (InputStream in = Files.newInputStream(file)) {
            for (int n; (n = in.read(buf)) != -1;) {
                read += n;
                need(read <= MAX_APK, "APK_SIZE");
                digest.update(buf, 0, n);
            }
        }
        need(read == size && Files.size(file) == size, "APK_CHANGED");
        return new Finger(size, HexFormat.of().formatHex(digest.digest()));
    }
    private static void equal(Finger a, Finger b, String status) throws Stop {
        need(a.bytes == b.bytes && a.sha.equalsIgnoreCase(b.sha), status);
    }
    // ProcessHandle snapshots are scoped to descendants actually observed from
    // this exact child. This is not a Windows Job Object / complete tree census.
    // The only permitted observed descendant is a verified direct Windows
    // console host that exits within the bounded wait. All others HOLD. On uncertain cleanup,
    // fail-stop this helper, leaving the private scratch path for the operator.
    private record Owned(ProcessHandle handle, java.time.Instant start, boolean consoleHost) {}
    private static void observe(Process p, Map<Long,Owned> known) throws Exception {
        if (!p.isAlive()) return;
        try (var stream = p.toHandle().descendants()) {
            for (ProcessHandle h : stream.toList()) {
                if (!h.isAlive()) continue;
                var start = h.info().startInstant();
                need(start.isPresent(), "CHILD_IDENTITY_UNCERTAIN");
                Owned old = known.get(h.pid());
                if (old == null) {
                    known.put(h.pid(),new Owned(h,start.get(),approvedHost(p,h)));
                } else {
                    need(old.start.equals(start.get()), "CHILD_IDENTITY_UNCERTAIN");
                }
            }
        }
    }
    // Caller independently validates the signed Microsoft Windows console host
    // and supplies its public binary digest. The helper binds that digest to the
    // canonical SystemRoot/System32/conhost.exe before any trusted tool starts.
    private static void configureConsoleHost(String pin) throws Exception {
        need(hash(pin),"CONSOLE_HOST_PIN");
        String sys=System.getenv("SystemRoot");
        if(sys==null) sys=System.getenv("SYSTEMROOT");
        need(sys!=null && !sys.isBlank(),"SYSTEMROOT_MISSING");
        Path root=dir(sys),system32=real(root.resolve("System32"));
        Path host=file(system32.resolve("conhost.exe"));
        need(below(system32,root) && host.getParent().equals(system32)
                && host.getFileName().toString().equalsIgnoreCase("conhost.exe")
                && fingerprint(host).sha.equalsIgnoreCase(pin),"CONSOLE_HOST_PIN");
        approvedConsoleHost=host;
        consoleHostPin=pin;
    }
    private static boolean approvedHost(Process leader,ProcessHandle child) {
        if(approvedConsoleHost==null || consoleHostPin==null || !leader.isAlive()) return false;
        try {
            // Only the exact direct relationship, command identity, canonical
            // system binary and approved digest. Unknown paths never qualify.
            var parent=child.parent();
            var command=child.info().command();
            if(parent.isEmpty() || !parent.get().equals(leader.toHandle()) || command.isEmpty()) return false;
            Path actual=file(local(command.get()));
            return actual.equals(approvedConsoleHost) && Files.isSameFile(actual,approvedConsoleHost)
                    && fingerprint(actual).sha.equalsIgnoreCase(consoleHostPin);
        } catch(Exception e) { return false; }
    }
    private static boolean onlyApprovedHost(Map<Long,Owned> known) {
        return known.size()<=1 && known.values().stream().allMatch(Owned::consoleHost);
    }
    private static void awaitApprovedHostExit(Map<Long,Owned> known) throws Exception {
        need(onlyApprovedHost(known),"UNEXPECTED_CHILD_DESCENDANT");
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
        for(Owned h:known.values()) {
            while(h.handle.isAlive() && same(h) && System.nanoTime()<end) Thread.sleep(25);
            need(!h.handle.isAlive(),"CONSOLE_HOST_RESIDUAL");
        }
    }
    private static boolean same(Owned h) {
        return h.handle.info().startInstant().filter(h.start::equals).isPresent();
    }
    private static void failStop() {
        System.out.println("HOLD CHILD_CLEANUP_UNCONFIRMED");
        System.out.println("HOLD_PHASE " + phase.name());
        System.out.println("CLEANUP_STATUS UNCONFIRMED_CHILD");
        System.out.println("SCRATCH_SHAPE NOT_INSPECTED");
        System.out.flush();
        Runtime.getRuntime().halt(2);
    }
    private static void stopOwned(Process p, Map<Long,Owned> known, ExecutorService pool) {
        try {
            observe(p,known);
            // Leader uses java.lang.Process, not a fresh PID lookup. Descendants
            // are only signalled after checking the captured start instant.
            for (Owned h : known.values()) {
                if (h.handle.isAlive()) {
                    if (!same(h)) failStop();
                    h.handle.destroyForcibly();
                }
            }
            if (p.isAlive()) p.destroyForcibly();
            if (!p.waitFor(5,TimeUnit.SECONDS)) failStop();
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            for (Owned h : known.values()) {
                while (h.handle.isAlive() && same(h) && System.nanoTime() < end) Thread.sleep(25);
                if (h.handle.isAlive()) failStop();
            }
            // Close the helper's own pipes in a bounded daemon task, not a
            // potentially blocked read/write worker or another process's handle.
            Future<?> closer = pool.submit(() -> {
                try { p.getOutputStream().close(); } catch (IOException ignored) {}
                try { p.getInputStream().close(); } catch (IOException ignored) {}
                try { p.getErrorStream().close(); } catch (IOException ignored) {}
            });
            closer.get(5,TimeUnit.SECONDS);
        } catch (Exception e) {
            failStop();
        } finally {
            pool.shutdownNow();
        }
    }
    // The command is a vector, never a shell command. Signing output is
    // discarded. Public verifier output is bounded and parsed internally.
    private static Result run(List<String> command, Path cwd, byte[] stdin, boolean capture)
            throws Exception {
        ProcessBuilder b = new ProcessBuilder(command).directory(cwd.toFile());
        Map<String,String> env = b.environment();
        String systemRoot = env.get("SystemRoot");
        if (systemRoot == null) systemRoot = env.get("SYSTEMROOT");
        need(systemRoot != null && !systemRoot.isBlank(), "SYSTEMROOT_MISSING");
        env.clear();
        env.put("SystemRoot", systemRoot);
        env.put("TEMP", cwd.toString());
        env.put("TMP", cwd.toString());
        b.redirectErrorStream(true);
        if (!capture) b.redirectOutput(ProcessBuilder.Redirect.DISCARD);
        Process p = b.start();
        activeTool = true;
        ExecutorService pool = Executors.newFixedThreadPool(3, r -> {
            Thread t = new Thread(r,"next-owned-child-pipe");
            t.setDaemon(true);
            return t;
        });
        Map<Long,Owned> known = new HashMap<>();
        try {
            Future<byte[]> result = capture ? pool.submit(() -> {
                byte[] buf = p.getInputStream().readNBytes(MAX_CAPTURE + 1);
                if (buf.length > MAX_CAPTURE) throw new IOException();
                return buf;
            }) : null;
            Future<?> writer = pool.submit(() -> {
                try (OutputStream out = p.getOutputStream()) {
                    if (stdin != null) out.write(stdin);
                }
                return null;
            });
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
            for (;;) {
                observe(p,known);
                need(onlyApprovedHost(known),"UNEXPECTED_CHILD_DESCENDANT");
                if (p.waitFor(100,TimeUnit.MILLISECONDS)) break;
                need(System.nanoTime() < end, "CHILD_TIMEOUT");
            }
            observe(p,known);
            need(onlyApprovedHost(known) && !p.isAlive(),"UNEXPECTED_CHILD_DESCENDANT");
            awaitApprovedHostExit(known);
            if (!known.isEmpty()) consoleHostsDrained++;
            writer.get(5,TimeUnit.SECONDS);
            byte[] bytes = capture ? result.get(5,TimeUnit.SECONDS) : new byte[0];
            return new Result(p.exitValue(), new String(bytes, StandardCharsets.UTF_8));
        } finally {
            stopOwned(p,known,pool);
            if(Path.of(command.get(0)).getFileName().toString().equalsIgnoreCase("java.exe"))
                exitedOwnedLeaders.add(p.pid());
            activeTool = false;
            need(onlyApprovedHost(known) && known.values().stream().noneMatch(h->h.handle.isAlive()),"UNEXPECTED_CHILD_DESCENDANT");
        }
    }
    private static List<String> signer(Path java, Path jar, String sub, String... args) {
        List<String> list = new ArrayList<>(List.of(java.toString(), "-Dfile.encoding=UTF-8",
                "-jar", jar.toString(), sub));
        list.addAll(List.of(args));
        return list;
    }
    private static long linesMatching(String text, String regex) {
        Pattern pattern = Pattern.compile(regex);
        return text.lines().filter(line -> pattern.matcher(line).matches()).count();
    }
    private static String literal(String value) { return Pattern.quote(value); }
    private static void identity(Path aapt, Path apk, Path cwd, Profile p) throws Exception {
        Result badging = run(List.of(aapt.toString(), "dump", "badging", apk.toString()), cwd, null, true);
        need(badging.exit == 0, "BADGING_FAILED");
        String text = badging.text;
        String identity = "^package: name='" + literal(p.pkg) + "' versionCode='" + p.code
                + "' versionName='" + literal(p.version) + "'(?: .*)?$";
        need(linesMatching(text, "^package:.*$") == 1 && linesMatching(text, identity) == 1,
                "APK_IDENTITY");
        need(linesMatching(text,"^sdkVersion:.*$") == 1 && linesMatching(text,"^sdkVersion:'24'$") == 1
                && linesMatching(text,"^targetSdkVersion:.*$") == 1
                && linesMatching(text,"^targetSdkVersion:'34'$") == 1,
                "APK_SDK");
        need(linesMatching(text, "^application-debuggable.*$") == 0, "APK_DEBUGGABLE");
    }
    private static void aligned(Path zipalign, Path apk, Path cwd) throws Exception {
        need(run(List.of(zipalign.toString(), "-c", "-v", "4", apk.toString()), cwd, null, true).exit == 0,
                "APK_ALIGNMENT");
    }
    // Deliberately narrow ZIP32 structure gate for unsigned APK only. Unsupported
    // ZIP variants fail closed. Exact local spans must cover [0, centralDir),
    // including data descriptors and alignment extra fields, with no hidden gap.
    private record ZipRow(String name, byte[] rawName, int flags, int method,
                          long crc, int compressed, int size, int local) {}
    private static void span(byte[] b,long off,long size) throws Stop {
        need(off >= 0 && size >= 0 && off <= b.length && size <= b.length-off, "ZIP_BOUNDS");
    }
    private static int u16(byte[] b,int off) throws Stop {
        span(b,off,2);
        return (b[off]&255) | ((b[off+1]&255)<<8);
    }
    private static long u32(byte[] b,int off) throws Stop {
        span(b,off,4);
        return (long)u16(b,off) | ((long)u16(b,off+2)<<16);
    }
    private static int bounded32(byte[] b,int off,int max) throws Stop {
        long v = u32(b,off);
        need(v <= max && v != 0xffffffffL,"ZIP64_OR_BOUND");
        return (int)v;
    }
    private static void extras(byte[] b,int off,int len) throws Stop {
        span(b,off,len);
        int end=off+len;
        int nonzero=end;
        while(nonzero>off && b[nonzero-1]==0) nonzero--;
        while(off<end) {
            // Android zipalign can encode padding as zero bytes in local extras.
            // A zero suffix is allowed, but never skip nonzero malformed fields.
            if(off>=nonzero) return;
            need(end-off>=4,"ZIP_EXTRA");
            int id=u16(b,off), n=u16(b,off+2);
            need(id!=1 && n<=end-off-4,"ZIP64_OR_EXTRA");
            off+=4+n;
        }
    }
    private static boolean signatureName(String name) {
        String upper=name.toUpperCase(Locale.ROOT);
        if(!upper.startsWith("META-INF/")) return false;
        String tail=upper.substring("META-INF/".length());
        if(tail.endsWith("/")) return false;
        String leaf=tail.substring(tail.lastIndexOf('/')+1);
        return leaf.equals("MANIFEST.MF") || leaf.endsWith(".SF") || leaf.endsWith(".RSA")
                || leaf.endsWith(".DSA") || leaf.endsWith(".EC") || leaf.startsWith("SIG-");
    }
    private static String safeName(byte[] raw) throws Stop {
        String name=new String(raw,StandardCharsets.UTF_8);
        need(raw.length>0 && Arrays.equals(raw,name.getBytes(StandardCharsets.UTF_8))
                && name.indexOf('\\')<0 && name.indexOf('\0')<0 && name.indexOf(':')<0
                && !name.startsWith("/"),"ZIP_NAME");
        String[] pieces=name.split("/",-1);
        for(int k=0;k<pieces.length;k++) {
            String x=pieces[k];
            need((!x.isEmpty() || k==pieces.length-1) && !x.equals(".") && !x.equals(".."),"ZIP_NAME");
        }
        need(!signatureName(name),"ZIP_V1_MATERIAL");
        return name;
    }
    private static void unsignedZip(Path apk) throws Exception {
        need(Files.size(apk)>0 && Files.size(apk)<=MAX_APK,"APK_SIZE");
        byte[] b;
        try(InputStream in=Files.newInputStream(apk)) { b=in.readNBytes((int)MAX_APK+1); }
        need(b.length>=22 && b.length<=MAX_APK,"APK_SIZE");
        int eocd=-1;
        for(int off=b.length-22;off>=Math.max(0,b.length-65557);off--) {
            if(u32(b,off)==0x06054b50L && off+22+u16(b,off+20)==b.length) {
                need(eocd<0,"ZIP_EOCD_AMBIGUOUS");
                eocd=off;
            }
        }
        need(eocd>=0,"ZIP_EOCD");
        int count=u16(b,eocd+10);
        int cdSize=bounded32(b,eocd+12,b.length), cd=bounded32(b,eocd+16,b.length);
        need(u16(b,eocd+4)==0 && u16(b,eocd+6)==0 && u16(b,eocd+8)==count
                && count>0 && count<=20000 && cd>0 && (long)cd+cdSize==eocd,"ZIP_CENTRAL");
        byte[] magic="APK Sig Block 42".getBytes(StandardCharsets.US_ASCII);
        need(cd<magic.length || !Arrays.equals(Arrays.copyOfRange(b,cd-magic.length,cd),magic),
                "ZIP_APK_SIG_BLOCK");
        List<ZipRow> rows=new ArrayList<>(count);
        Set<String> names=new HashSet<>();
        Map<String,String> foldedNames=new HashMap<>();
        long total=0;
        int off=cd;
        for(int i=0;i<count;i++) {
            need(off<=eocd-46 && u32(b,off)==0x02014b50L,"ZIP_CENTRAL");
            int flags=u16(b,off+8), method=u16(b,off+10);
            // Only documented deflate option bits, descriptor and UTF-8 flag.
            need((flags & ~0x080e)==0 && (method==0 || method==8),"ZIP_FLAGS_METHOD");
            long crc=u32(b,off+16);
            int compressed=bounded32(b,off+20,b.length), size=bounded32(b,off+24,(int)MAX_APK);
            int nl=u16(b,off+28), xl=u16(b,off+30), cl=u16(b,off+32);
            int local=bounded32(b,off+42,cd);
            need(u16(b,off+34)==0 && nl>0 && (long)off+46+nl+xl+cl<=eocd
                    && local<cd && (method!=0 || compressed==size),"ZIP_CENTRAL");
            byte[] raw=Arrays.copyOfRange(b,off+46,off+46+nl);
            String name=safeName(raw);
            need(names.add(name),"ZIP_DUPLICATE_NAME");
            String previous=foldedNames.putIfAbsent(name.toUpperCase(Locale.ROOT),name);
            // Android resource shrinking legitimately emits distinct case-sensitive
            // flat res/ filenames. The signer never extracts ZIP entries. Only
            // this safe ASCII resource-name case pair is allowed; all other
            // folded collisions remain fail-closed.
            need(previous==null || (previous.matches("res/[A-Za-z0-9][A-Za-z0-9_.-]*")
                    && name.matches("res/[A-Za-z0-9][A-Za-z0-9_.-]*")),"ZIP_CASE_COLLISION");
            extras(b,off+46+nl,xl);
            total+=size;
            need(total<=512L*1024*1024,"ZIP_INFLATED_BOUND");
            rows.add(new ZipRow(name,raw,flags,method,crc,compressed,size,local));
            off+=46+nl+xl+cl;
        }
        need(off==eocd,"ZIP_CENTRAL_SPAN");
        rows.sort(Comparator.comparingInt(ZipRow::local));
        int cursor=0;
        for(int i=0;i<rows.size();i++) {
            ZipRow r=rows.get(i);
            int next=i+1<rows.size()?rows.get(i+1).local:cd, p=r.local;
            need(p==cursor && p<=next-30 && u32(b,p)==0x04034b50L,"ZIP_LOCAL_SPAN");
            int nl=u16(b,p+26), xl=u16(b,p+28);
            need((long)p+30+nl+xl<=next && u16(b,p+6)==r.flags && u16(b,p+8)==r.method
                    && Arrays.equals(Arrays.copyOfRange(b,p+30,p+30+nl),r.rawName),"ZIP_LOCAL_HEADER");
            extras(b,p+30+nl,xl);
            long lcrc=u32(b,p+14), lc=u32(b,p+18), ls=u32(b,p+22);
            int data=p+30+nl+xl;
            long end=(long)data+r.compressed;
            need(end<=next,"ZIP_LOCAL_DATA");
            if((r.flags&8)==0) {
                need(lcrc==r.crc && lc==r.compressed && ls==r.size && end==next,"ZIP_LOCAL_DATA");
            } else {
                need((lcrc==0 || lcrc==r.crc) && (lc==0 || lc==r.compressed)
                        && (ls==0 || ls==r.size),"ZIP_LOCAL_HEADER");
                int d=(int)end;
                if(next-d==16) { need(u32(b,d)==0x08074b50L,"ZIP_DESCRIPTOR"); d+=4; }
                need(next-d==12 && u32(b,d)==r.crc && u32(b,d+4)==r.compressed
                        && u32(b,d+8)==r.size,"ZIP_DESCRIPTOR");
            }
            cursor=next;
        }
        need(cursor==cd,"ZIP_LOCAL_SPAN");
        // ZipFile metadata must agree with the manually parsed directory.
        // Inflate the exact compressed span ourselves to reject ignored trailing
        // compressed bytes as well as CRC or inflated-length mismatches.
        Map<String,ZipRow> byName=new HashMap<>();
        for(ZipRow row:rows) byName.put(row.name,row);
        try(java.util.zip.ZipFile zip=new java.util.zip.ZipFile(apk.toFile(),StandardCharsets.UTF_8)) {
            need(zip.size()==count,"ZIP_ENTRY_COUNT");
            var entries=zip.entries();
            byte[] buf=new byte[65536];
            while(entries.hasMoreElements()) {
                var entry=entries.nextElement();
                ZipRow r=byName.remove(entry.getName());
                need(r!=null && entry.getSize()==r.size && entry.getCompressedSize()==r.compressed
                        && entry.getCrc()==r.crc && entry.getMethod()==r.method,"ZIP_ENTRY_METADATA");
                java.util.zip.CRC32 c=new java.util.zip.CRC32();
                long read=0;
                int data=r.local+30+u16(b,r.local+26)+u16(b,r.local+28);
                if(r.method==0) {
                    c.update(b,data,r.compressed);
                    read=r.compressed;
                } else {
                    var inflater=new java.util.zip.Inflater(true);
                    try {
                        inflater.setInput(b,data,r.compressed);
                        while(!inflater.finished()) {
                            int n=inflater.inflate(buf);
                            need(n>0 || inflater.finished(),"ZIP_DEFLATE");
                            read+=n;
                            need(read<=r.size,"ZIP_INFLATE_BOUND");
                            c.update(buf,0,n);
                        }
                        need(inflater.getBytesRead()==r.compressed,"ZIP_DEFLATE_TRAILING");
                    } finally { inflater.end(); }
                }
                need(read==r.size && c.getValue()==r.crc,"ZIP_CRC");
            }
            need(byName.isEmpty(),"ZIP_ENTRY_COUNT");
        }
    }
    private static void unsigned(Path java, Path jar, Path apk, Path cwd) throws Exception {
        Result v = run(signer(java,jar,"verify","--min-sdk-version","24","--verbose",apk.toString()),cwd,null,true);
        // Reject all other failures (e.g. signer mismatch, malformed archive).
        // AGP unsigned output must yield this exact missing-JAR-signature diagnostic.
        need(v.exit != 0 && linesMatching(v.text, "^DOES NOT VERIFY$") == 1
                && linesMatching(v.text, "^ERROR: Missing META-INF/MANIFEST\\.MF$") == 1
                && linesMatching(v.text, "^ERROR:.*$") == 1, "UNSIGNED_PROOF");
    }
    private static void signed(Path java, Path jar, Path apk, Path cwd, String cert) throws Exception {
        Result v = run(signer(java,jar,"verify","--min-sdk-version","24","--verbose","--print-certs",apk.toString()),cwd,null,true);
        need(v.exit == 0 && linesMatching(v.text,"^Verifies$") == 1
                && linesMatching(v.text,"^Number of signers: 1$") == 1
                && linesMatching(v.text,"^Verified using v2 scheme \\(APK Signature Scheme v2\\): true$") == 1
                && linesMatching(v.text,"^Signer #[0-9]+ certificate SHA-256 digest:.*$") == 1
                && linesMatching(v.text,"(?i)^Signer #1 certificate SHA-256 digest: " + cert + "$") == 1,
                "SIGNED_CERT_OR_SCHEME");
    }
    private static String property(Properties props,String key) throws Stop {
        String s = props.getProperty(key);
        need(s != null && !s.isBlank() && s.length() <= 4096
                && s.indexOf('\r') < 0 && s.indexOf('\n') < 0 && s.indexOf('\0') < 0,
                "INVALID_PROPERTIES");
        return s;
    }
    // Usage: mode, source dir, explicit owner signing project root, private work
    // dir, aligned unsigned APK, exact output path, expected SHA, expected size,
    // approved certificate SHA256, tools dir (SDK/build-tools/34.0.0), Java home,
    // externally reviewed SHA256 pins of java.exe, apksigner.jar, aapt.exe, zipalign.exe,
    // and independently Authenticode-verified canonical System32/conhost.exe.
    // No secrets or alias passed from the caller. The configured alias is
    // nonsecret key-selection metadata passed to the signer command line.
    // Windows JDK17 BasicFileAttributes.isOther() reports device/reparse
    // points; NOFOLLOW_LINKS plus isSymbolicLink/isOther and exact canonical
    // location reject them. No recursive deletion or traversal. Caller owns
    // exclusive private work, with no concurrent mutation.
    private record Scratch(Path path,Path work,java.nio.file.attribute.UserPrincipal owner,
                           java.nio.file.attribute.FileTime created) {}
    private static java.nio.file.attribute.BasicFileAttributes ordinary(Path path,boolean directory)
            throws Exception {
        var a=Files.readAttributes(path,java.nio.file.attribute.BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
        need(!a.isSymbolicLink() && !a.isOther() && (directory?a.isDirectory():a.isRegularFile())
                && path.equals(path.toRealPath()),"SCRATCH_UNSAFE");
        return a;
    }
    private static Scratch newScratch(Path work) throws Exception {
        Path p=Files.createTempDirectory(work,"next-sign-");
        cleanup=new Cleanup(CleanupStatus.PRESERVED_UNSAFE,ScratchShape.NOT_INSPECTED);
        var attrs=ordinary(p,true);
        var owner=Files.getOwner(p,LinkOption.NOFOLLOW_LINKS);
        need(p.getParent().equals(work) && p.getFileName().toString().matches("next-sign-[0-9]+")
                && owner.equals(Files.getOwner(work,LinkOption.NOFOLLOW_LINKS)),"SCRATCH_UNSAFE");
        return new Scratch(p,work,owner,attrs.creationTime());
    }
    private static void recheckRoot(Scratch sc) throws Exception {
        var attrs=ordinary(sc.path,true);
        need(sc.path.getParent().equals(sc.work) && sc.path.getFileName().toString().matches("next-sign-[0-9]+")
                && sc.created.equals(attrs.creationTime())
                && sc.owner.equals(Files.getOwner(sc.path,LinkOption.NOFOLLOW_LINKS)),"SCRATCH_UNSAFE");
    }
    private static void recheckChild(Scratch sc,Path path,Path parent,boolean directory,long max) throws Exception {
        recheckRoot(sc);
        need(path.getParent().equals(parent) && below(path,sc.path),"SCRATCH_UNSAFE");
        if(!parent.equals(sc.path)) {
            ordinary(parent,true);
            need(sc.owner.equals(Files.getOwner(parent,LinkOption.NOFOLLOW_LINKS)),"SCRATCH_UNSAFE");
        }
        var attrs=ordinary(path,directory);
        need(sc.owner.equals(Files.getOwner(path,LinkOption.NOFOLLOW_LINKS))
                && (directory || attrs.size()<=max),"SCRATCH_UNSAFE");
    }
    private static List<Path> children(Path directory) throws Exception {
        List<Path> result=new ArrayList<>();
        try(DirectoryStream<Path> stream=Files.newDirectoryStream(directory)) {
            for(Path p:stream) {
                need(result.size()<16,"SCRATCH_UNKNOWN");
                result.add(p);
            }
        }
        return result;
    }
    // Only signed.apk and exact JVM perfdata names belonging to the current
    // user and confirmed exited owned leaders are eligible. No file contents
    // are read, and unknown files are preserved. The known JVM directory may
    // legitimately be empty after its Java process exits.
    private static Cleanup cleanScratch(Scratch sc) {
        if(activeTool) return new Cleanup(CleanupStatus.UNCONFIRMED_CHILD,ScratchShape.NOT_INSPECTED);
        ScratchShape shape=ScratchShape.NOT_INSPECTED;
        List<Path> files=new ArrayList<>(), dirs=new ArrayList<>();
        try {
            recheckRoot(sc);
            String user=System.getProperty("user.name","");
            String perfDir=user.matches("[A-Za-z0-9_.-]{1,100}")?"hsperfdata_"+user:"";
            boolean temp=false,jvm=false;
            for(Path child:children(sc.path)) {
                String name=child.getFileName().toString();
                if(name.equals("signed.apk")) {
                    recheckChild(sc,child,sc.path,false,MAX_APK);
                    temp=true; files.add(child);
                } else if(!perfDir.isEmpty() && name.equals(perfDir)) {
                    recheckChild(sc,child,sc.path,true,0);
                    for(Path leaf:children(child)) {
                        recheckChild(sc,leaf,child,false,1_048_576);
                        if(exitedOwnedLeaders.stream().noneMatch(pid->leaf.getFileName().toString().equals(Long.toString(pid))))
                            return new Cleanup(CleanupStatus.PRESERVED_UNKNOWN,ScratchShape.JVM_ENTRY_UNOWNED);
                        files.add(leaf);
                    }
                    dirs.add(child); jvm=true;
                } else if(exitedOwnedLeaders.stream().anyMatch(pid->name.equals("hsperfdata_"+pid))) {
                    recheckChild(sc,child,sc.path,false,1_048_576);
                    files.add(child); jvm=true;
                } else {
                    // Classify unsafe links separately without following them.
                    var a=Files.readAttributes(child,java.nio.file.attribute.BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
                    need(!a.isOther() && !a.isSymbolicLink(),"SCRATCH_UNSAFE");
                    ScratchShape unknown=name.startsWith("hsperfdata_")?ScratchShape.PERF_NAME_OTHER:
                            (a.isDirectory()?ScratchShape.OTHER_DIRECTORY:
                                (a.isRegularFile()?ScratchShape.OTHER_FILE:ScratchShape.UNSAFE));
                    return new Cleanup(unknown==ScratchShape.UNSAFE?CleanupStatus.PRESERVED_UNSAFE:
                            CleanupStatus.PRESERVED_UNKNOWN,unknown);
                }
                need(files.size()+dirs.size()<=16,"SCRATCH_UNKNOWN");
            }
            shape=temp?(jvm?ScratchShape.TEMP_AND_KNOWN_JVM:ScratchShape.TEMP_ONLY)
                      :(jvm?ScratchShape.KNOWN_JVM_ONLY:ScratchShape.EMPTY);
            // Validate all entries before any deletion; recheck immediately
            // before each individual delete and never follow links.
            for(Path file:files) {
                recheckChild(sc,file,file.getParent(),false,file.getFileName().toString().equals("signed.apk")?MAX_APK:1_048_576);
                Files.delete(file);
            }
            for(Path dir:dirs) {
                recheckChild(sc,dir,sc.path,true,0);
                need(children(dir).isEmpty(),"SCRATCH_UNKNOWN");
                Files.delete(dir);
            }
            recheckRoot(sc);
            need(children(sc.path).isEmpty(),"SCRATCH_UNKNOWN");
            Files.delete(sc.path);
            return new Cleanup(CleanupStatus.REMOVED,shape);
        } catch(Stop e) {
            if(e.status.equals("SCRATCH_UNKNOWN")) return new Cleanup(CleanupStatus.PRESERVED_UNKNOWN,ScratchShape.OTHER);
            return new Cleanup(CleanupStatus.PRESERVED_UNSAFE,ScratchShape.UNSAFE);
        } catch(Exception e) {
            return new Cleanup(CleanupStatus.DELETE_FAILED,shape);
        }
    }
    private static Finger execute(String[] a) throws Exception {
        need(a.length == 16 && System.getProperty("os.name").startsWith("Windows")
                && Runtime.version().feature() == 17, "INVALID_INVOCATION");
        Profile p = profile(a[0]);
        phase = Phase.PATHS;
        Path source = dir(a[1]), ownerRoot = dir(a[2]), work = dir(a[3]);
        Path input = file(local(a[4]));
        Path finalRequested = local(a[5]);
        Path outputParent = dir(finalRequested.getParent().toString());
        Path output = outputParent.resolve(finalRequested.getFileName());
        String expectedSha = a[6], cert = a[8];
        need(hash(expectedSha) && hash(cert), "INVALID_PIN");
        long bytes = Long.parseLong(a[7]);
        need(bytes > 0 && bytes <= MAX_APK, "APK_SIZE");
        need(separate(source,ownerRoot) && separate(source,work) && separate(ownerRoot,work),
                "ROOTS_NOT_SEPARATE");
        need(below(input,work) && outputParent.equals(work)
                && !Files.exists(output,LinkOption.NOFOLLOW_LINKS)
                && !output.equals(input) && output.toString().endsWith(".apk"), "INVALID_OUTPUT_OR_INPUT");
        Path tools = dir(a[9]), jdk = dir(a[10]);
        need(tools.getFileName().toString().equals("34.0.0"), "TOOL_VERSION");
        need(separate(tools,source) && separate(tools,ownerRoot) && separate(tools,work)
                && separate(jdk,source) && separate(jdk,ownerRoot) && separate(jdk,work), "TOOL_ROOT_OVERLAP");
        Path java = file(jdk.resolve("bin/java.exe")), jar = file(tools.resolve("lib/apksigner.jar"));
        Path aapt = file(tools.resolve("aapt.exe")), zipalign = file(tools.resolve("zipalign.exe"));
        need(below(java,jdk) && below(jar,tools) && below(aapt,tools) && below(zipalign,tools), "TOOL_ESCAPE");
        // Ensure the explicitly selected JDK is the very one running the helper.
        need(Files.isSameFile(jdk,Path.of(System.getProperty("java.home"))), "JDK_MISMATCH");
        phase = Phase.TOOL_PINS;
        Path[] pinnedTools = {java,jar,aapt,zipalign};
        for (int i = 0; i < pinnedTools.length; i++) {
            need(hash(a[11+i]) && fingerprint(pinnedTools[i]).sha.equalsIgnoreCase(a[11+i]), "TOOL_DIGEST");
        }
        configureConsoleHost(a[15]);
        phase = Phase.INPUT_PIN;
        Finger expected = new Finger(bytes,expectedSha);
        equal(fingerprint(input),expected,"INPUT_DIGEST");
        Scratch ownedScratch = newScratch(work);
        Path scratch = ownedScratch.path;
        Path temp = scratch.resolve("signed.apk");
        byte[] passwordBytes = null;
        Exception primary = null;
        Phase primaryPhase = null;
        try {
            phase = Phase.ZIP_STRUCTURE;
            unsignedZip(input);
            phase = Phase.PRE_IDENTITY;
            identity(aapt,input,scratch,p);
            phase = Phase.PRE_ALIGNMENT;
            aligned(zipalign,input,scratch);
            phase = Phase.PRE_UNSIGNED;
            unsigned(java,jar,input,scratch);
            equal(fingerprint(input),expected,"INPUT_CHANGED");
            phase = Phase.OWNER_CONFIG;
            // Only now access explicitly selected owner configuration internally.
            Path keyDir = real(ownerRoot.resolve("keystore"));
            need(Files.isDirectory(keyDir) && below(keyDir,ownerRoot) && separate(keyDir,source)
                    && separate(keyDir,work), "KEY_DIRECTORY_ESCAPE");
            Path prop = file(keyDir.resolve("keystore.properties"));
            need(prop.getParent().equals(keyDir) && Files.size(prop) <= 65536, "PROPERTIES_ESCAPE");
            Properties props = new Properties();
            try (InputStream in = Files.newInputStream(prop)) { props.load(in); }
            try {
                String storeValue = property(props,"storeFile");
                String alias = property(props,"keyAlias");
                Path relativeBase = p.inventory ? ownerRoot : keyDir;
                Path storePath = Path.of(storeValue);
                Path store = file(storePath.isAbsolute() ? local(storeValue) : relativeBase.resolve(storePath));
                need(below(store,keyDir) && separate(store,source) && separate(store,work), "KEYSTORE_ESCAPE");
                String ksPassword = property(props,"storePassword");
                String keyPassword = property(props,"keyPassword");
                passwordBytes = (ksPassword + "\n" + keyPassword + "\n").getBytes(StandardCharsets.UTF_8);
                need(passwordBytes.length <= 4096, "PASSWORD_INPUT_LIMIT");
                equal(fingerprint(input),expected,"INPUT_CHANGED");
                phase = Phase.SIGN;
                Result sign = run(signer(java,jar,"sign","--ks",store.toString(),"--ks-key-alias",alias,
                        "--ks-pass","stdin","--key-pass","stdin","--pass-encoding","utf-8",
                        "--min-sdk-version","24","--v1-signing-enabled","false","--v2-signing-enabled","true",
                        "--v3-signing-enabled","true","--v4-signing-enabled","false",
                        "--out",temp.toString(),input.toString()),scratch,passwordBytes,false);
                need(sign.exit == 0,"SIGN_FAILED");
            } finally {
                props.clear();
                if (passwordBytes != null) Arrays.fill(passwordBytes,(byte)0);
            }
            Path signedFile = file(temp);
            need(signedFile.equals(temp) && below(signedFile,scratch),"OUTPUT_ESCAPE");
            phase = Phase.POST_IDENTITY;
            identity(aapt,signedFile,scratch,p);
            phase = Phase.POST_ALIGNMENT;
            aligned(zipalign,signedFile,scratch);
            phase = Phase.POST_VERIFY;
            signed(java,jar,signedFile,scratch,cert);
            phase = Phase.OUTPUT;
            equal(fingerprint(input),expected,"INPUT_CHANGED");
            Finger result = fingerprint(signedFile);
            need(!Files.exists(output,LinkOption.NOFOLLOW_LINKS),"OUTPUT_EXISTS");
            // No REPLACE_EXISTING: a race creating the output is a failed attempt.
            Files.move(signedFile,output);
            equal(fingerprint(output),result,"OUTPUT_CHANGED");
            return result;
        } catch(Exception e) {
            primary=e;
            primaryPhase=phase;
            throw e;
        } finally {
            cleanup=cleanScratch(ownedScratch);
            if(primary!=null) {
                // Cleanup must never mask the primary HOLD phase and enum.
                phase=primaryPhase;
            } else if(cleanup.status!=CleanupStatus.REMOVED) {
                phase=Phase.SCRATCH_CLEANUP;
                throw new Stop("SCRATCH_CLEANUP_FAILED");
            }
        }
    }
    public static void main(String[] args) {
        try {
            Finger f = execute(args);
            System.out.println("SIGNED_VERIFIED SHA256=" + f.sha + " BYTES=" + f.bytes
                    + " CONSOLE_HOST_DRAINED=" + consoleHostsDrained
                    + " CLEANUP_STATUS=" + cleanup.status.name() + " SCRATCH_SHAPE=" + cleanup.shape.name());
        } catch (Stop e) {
            System.out.println("HOLD " + e.status);
            System.out.println("HOLD_PHASE " + phase.name());
            System.out.println("CLEANUP_STATUS " + cleanup.status.name());
            System.out.println("SCRATCH_SHAPE " + cleanup.shape.name());
            System.exit(2);
        } catch (Exception e) {
            // No exception message, stack trace, child output, path or properties.
            System.out.println("HOLD LOCAL_SIGNER_ERROR");
            System.out.println("HOLD_PHASE " + phase.name());
            System.out.println("CLEANUP_STATUS " + cleanup.status.name());
            System.out.println("SCRATCH_SHAPE " + cleanup.shape.name());
            System.exit(2);
        }
    }
}
