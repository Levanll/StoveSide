$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
[Console]::OutputEncoding = [Text.UTF8Encoding]::new()
$root = $null
$canCleanup = $true
$passed = $false
$stage = 'INITIAL'
$script:privateStage = 'NONE'
function Run-Private([string]$exe,[string[]]$argv,[string]$cwd,[int]$milliseconds) {
    $script:privateStage = 'PROCESS_INIT'
    $si = [Diagnostics.ProcessStartInfo]::new()
    $si.FileName = $exe
    $si.WorkingDirectory = $cwd
    $si.UseShellExecute = $false
    $si.CreateNoWindow = $true
    $si.RedirectStandardOutput = $true
    $si.RedirectStandardError = $true
    foreach ($arg in $argv) { $si.ArgumentList.Add($arg) }
    $p = [Diagnostics.Process]::new()
    $p.StartInfo = $si
    try {
        $script:privateStage = 'PROCESS_START'
        if (-not $p.Start()) { throw 'PROCESS_START' }
        $script:privateStage = 'PROCESS_PIPES'
        $outTask = $p.StandardOutput.ReadToEndAsync()
        $errTask = $p.StandardError.ReadToEndAsync()
        $script:privateStage = 'PROCESS_WAIT'
        if (-not $p.WaitForExit($milliseconds)) {
            $script:canCleanup = $false
            if (-not $p.HasExited) { $p.Kill(); [void]$p.WaitForExit(5000) }
            throw 'PROCESS_TIMEOUT'
        }
        $script:privateStage = 'PIPE_WAIT'
        if (-not $outTask.Wait(5000) -or -not $errTask.Wait(5000)) {
            $script:canCleanup = $false
            throw 'PIPE_TIMEOUT'
        }
        $script:privateStage = 'CAPTURE_CHECK'
        $out = $outTask.Result
        $err = $errTask.Result
        if ($out.Length -gt 100000 -or $err.Length -gt 100000) { throw 'CAPTURE_CAP' }
        $script:privateStage = 'PROCESS_RETURN'
        return @{ Exit = $p.ExitCode; Out = $out; Err = $err }
    } finally { $p.Dispose() }
}
try {
    $stage = 'SOURCE_PATH'
    $source = (Resolve-Path -LiteralPath $env:GITHUB_WORKSPACE).Path
    $stage = 'RUNNER_TEMP_PATH'
    $temp = (Resolve-Path -LiteralPath $env:RUNNER_TEMP).Path
    $stage = 'JDK_ROOT'
    $jdk = (Resolve-Path -LiteralPath $env:JAVA_HOME).Path
    Write-Output 'QA_LOCAL_SIGNER_JDK_ROOT=PASS'
    $stage = 'SDK_ROOT'
    $sdk = if ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT } else { $env:ANDROID_HOME }
    if (-not $sdk) { throw 'SDK_MISSING' }
    $stage = 'SDK34_BUILD_TOOLS'
    $tools = (Resolve-Path -LiteralPath (Join-Path $sdk 'build-tools\34.0.0')).Path
    Write-Output 'QA_LOCAL_SIGNER_SDK34_BUILD_TOOLS=PASS'
    $java = Join-Path $jdk 'bin\java.exe'
    $javac = Join-Path $jdk 'bin\javac.exe'
    $checks = @(
        @{ Id='JAVA_PATH'; Path=$java },
        @{ Id='JAVAC_PATH'; Path=$javac },
        @{ Id='AAPT_PATH'; Path=(Join-Path $tools 'aapt.exe') },
        @{ Id='ZIPALIGN_PATH'; Path=(Join-Path $tools 'zipalign.exe') },
        @{ Id='APKSIGNER_PATH'; Path=(Join-Path $tools 'lib\apksigner.jar') },
        @{ Id='SDK34_PLATFORM'; Path=(Join-Path $sdk 'platforms\android-34\android.jar') }
    )
    foreach ($item in $checks) {
        $stage = $item.Id
        if (-not (Test-Path -LiteralPath $item.Path -PathType Leaf)) { throw 'TOOL_MISSING' }
        Write-Output "QA_LOCAL_SIGNER_$($item.Id)=PASS"
    }
    $stage = 'CONSOLE_HOST_SIGNATURE'
    $sysRoot = (Resolve-Path -LiteralPath $env:SystemRoot).Path
    $system32 = (Resolve-Path -LiteralPath (Join-Path $sysRoot 'System32')).Path
    $conhost = (Resolve-Path -LiteralPath (Join-Path $system32 'conhost.exe')).Path
    if ([IO.Path]::GetDirectoryName($conhost) -cne $system32 -or
        (((Get-Item -LiteralPath $conhost).Attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0)) {
        throw 'CONSOLE_HOST_PATH'
    }
    $signature = Get-AuthenticodeSignature -FilePath $conhost
    if ($signature.Status.ToString() -cne 'Valid' -or -not $signature.SignerCertificate -or
        $signature.SignerCertificate.Subject -notmatch '(^|,\s*)CN=Microsoft Windows(,|$)' -or
        $signature.SignerCertificate.Subject -notmatch '(^|,\s*)O=Microsoft Corporation(,|$)') {
        throw 'CONSOLE_HOST_SIGNATURE'
    }
    Write-Output 'QA_LOCAL_SIGNER_CONSOLE_HOST_SIGNATURE=PASS'
    $stage = 'CONSOLE_HOST_PIN'
    $consoleHostPin = (Get-FileHash -LiteralPath $conhost -Algorithm SHA256).Hash.ToLowerInvariant()
    if ($consoleHostPin -cnotmatch '^[a-f0-9]{64}$') { throw 'CONSOLE_HOST_PIN' }
    Write-Output "QA_LOCAL_SIGNER_CONSOLE_HOST_PIN=$consoleHostPin"
    $stage = 'SCRATCH_CREATE'
    $root = Join-Path $temp ('next-signer-synthetic-' + [Guid]::NewGuid().ToString('N'))
    if (Test-Path -LiteralPath $root) { throw 'ROOT_EXISTS' }
    [void](New-Item -ItemType Directory -Path $root)
    $root = (Resolve-Path -LiteralPath $root).Path
    $build = Join-Path $root 'classes'
    [void](New-Item -ItemType Directory -Path $build)
    Write-Output 'QA_LOCAL_SIGNER_SCRATCH_CREATE=PASS'
    $stage = 'HELPER_DIGEST'
    $helper = Join-Path $source '.github\qa\NextLocalSigner.java'
    $fixture = Join-Path $source '.github\qa\NextSignerSyntheticQA.java'
    if ((Get-FileHash -LiteralPath $helper -Algorithm SHA256).Hash.ToLowerInvariant() -ne
        '3472bb12e4049554e2a9f90a19939fe57d5154d37ca559a1cedd93ddc0e31375') {
        throw 'HELPER_DIGEST'
    }
    Write-Output 'QA_LOCAL_SIGNER_HELPER_DIGEST=PASS'
    $stage = 'JAVAC_WRAPPER'
    $compile = Run-Private $javac @('-XDrawDiagnostics','-encoding','UTF-8','--release','17','-d',$build,$helper,$fixture) $root 60000
    $stage = 'JAVAC_RESULT'
    if ($compile.Exit -ne 0) {
        Write-Output 'QA_LOCAL_SIGNER_JAVAC_EXIT=NONZERO'
        # Compiler-only input is reviewed public source, not signing config.
        # Expose at most eight diagnostic IDs and positions, never raw text.
        $matches = [regex]::Matches(($compile.Out + [char]10 + $compile.Err),
            '(?m)^(?:[^\r\n]*[\\/])?(NextLocalSigner\.java|NextSignerSyntheticQA\.java):([0-9]{1,5}):([0-9]{1,4}): (compiler\.err\.[a-z0-9_.]{1,100})(?::|$)')
        $limit = [Math]::Min(8,$matches.Count)
        for($i=0;$i -lt $limit;$i++) {
            $m=$matches[$i]
            Write-Output ("QA_LOCAL_SIGNER_JAVAC_DIAGNOSTIC={0}:{1}:{2}:{3}" -f
                $m.Groups[1].Value,$m.Groups[2].Value,$m.Groups[3].Value,$m.Groups[4].Value)
        }
        if ($limit -eq 0) { Write-Output 'QA_LOCAL_SIGNER_JAVAC_DIAGNOSTIC=UNCLASSIFIED' }
        throw 'COMPILE_HOLD'
    }
    Write-Output 'QA_LOCAL_SIGNER_JAVAC_EXIT=ZERO'
    if ($compile.Out.Trim() -ne '' -or $compile.Err.Trim() -ne '') {
        Write-Output 'QA_LOCAL_SIGNER_JAVAC_OUTPUT=UNEXPECTED'
        throw 'COMPILE_OUTPUT_HOLD'
    }
    Write-Output 'QA_LOCAL_SIGNER_JAVAC17=PASS'
    $stage = 'FIXTURE_WRAPPER'
    $run = Run-Private $java @('-cp',$build,'NextSignerSyntheticQA',$source,$root,$tools,$build,$consoleHostPin) $root 720000
    $stage = 'FIXTURE_RESULT'
    $actual = @($run.Out -split '\r?\n' | Where-Object { $_ -ne '' })
    $expected = @(
        'QA_LOCAL_SIGNER_RES_CASE_PAIR=PASS',
        'QA_LOCAL_SIGNER_EXACT_DUPLICATE_REFUSED=PASS',
        'QA_LOCAL_SIGNER_OUTSIDE_CASE_REFUSED=PASS',
        'QA_LOCAL_SIGNER_MIXED_CASE_PREFIX_REFUSED=PASS',
        'QA_LOCAL_SIGNER_CLEANUP_EMPTY=PASS',
        'QA_LOCAL_SIGNER_CLEANUP_KNOWN_JVM=PASS',
        'QA_LOCAL_SIGNER_CLEANUP_UNKNOWN_PRESERVED=PASS',
        'QA_LOCAL_SIGNER_CLEANUP_UNOWNED_PID_PRESERVED=PASS',
        'QA_LOCAL_SIGNER_HELPER_CLEANUP=INVENTORY_REMOVED',
        '__INVENTORY_SHAPE__',
        'QA_LOCAL_SIGNER_INVENTORY_SYNTHETIC_SIGNED=PASS',
        'QA_LOCAL_SIGNER_HELPER_CLEANUP=STOVE_REMOVED',
        '__STOVE_SHAPE__',
        'QA_LOCAL_SIGNER_STOVE_SYNTHETIC_SIGNED=PASS',
        'QA_LOCAL_SIGNER_WINDOWS_HOST_DRAIN=PASS',
        'QA_LOCAL_SIGNER_PRESIGNED_REFUSED=PASS',
        'QA_LOCAL_SIGNER_WRONG_CERT_REFUSED=PASS',
        'QA_LOCAL_SIGNER_WRONG_DIGEST_REFUSED=PASS',
        'QA_LOCAL_SIGNER_ROOT_OVERLAP_REFUSED=PASS',
        'QA_LOCAL_SIGNER_KEYSTORE_ESCAPE_REFUSED=PASS',
        'QA_LOCAL_SIGNER_WRONG_PACKAGE_REFUSED=PASS',
        'QA_LOCAL_SIGNER_OUTPUT_EXISTS_REFUSED=PASS',
        'QA_LOCAL_SIGNER_MALFORMED_ZIP_REFUSED=PASS',
        'QA_LOCAL_SIGNER_DISCARD_CHILD_OUTPUT=PASS',
        'QA_LOCAL_SIGNER_CHILD_CAPTURE_CAP=PASS',
        'QA_LOCAL_SIGNER_OWNED_DESCENDANT_GONE=PASS',
        'QA_LOCAL_SIGNER_OWNED_TIMEOUT_GONE=PASS',
        'QA_LOCAL_SIGNER_SYNTHETIC_ONLY=PASS'
    )
    if ($run.Exit -ne 0 -or $run.Err.Trim() -ne '' -or $actual.Count -ne $expected.Count) {
        # Only recognized fixed fixture markers can be surfaced, not a child log.
        foreach ($line in $actual) {
            if ($expected -ccontains $line -or $line -cmatch '^QA_LOCAL_SIGNER_HOLD=[A-Z_]{1,50}$' -or
                $line -cmatch '^QA_LOCAL_SIGNER_HELPER_HOLD=(INVENTORY|STOVE)_(INVALID_MODE|INVALID_LOCAL_PATH|SYMLINK_REFUSED|EXPECTED_DIRECTORY|EXPECTED_FILE|APK_SIZE|APK_CHANGED|CHILD_IDENTITY_UNCERTAIN|SYSTEMROOT_MISSING|UNEXPECTED_CHILD_DESCENDANT|CHILD_TIMEOUT|BADGING_FAILED|APK_IDENTITY|APK_SDK|APK_DEBUGGABLE|APK_ALIGNMENT|ZIP_BOUNDS|ZIP64_OR_BOUND|ZIP_EXTRA|ZIP64_OR_EXTRA|ZIP_NAME|ZIP_V1_MATERIAL|ZIP_EOCD_AMBIGUOUS|ZIP_EOCD|ZIP_CENTRAL|ZIP_APK_SIG_BLOCK|ZIP_FLAGS_METHOD|ZIP_DUPLICATE_NAME|ZIP_CASE_COLLISION|ZIP_INFLATED_BOUND|ZIP_CENTRAL_SPAN|ZIP_LOCAL_SPAN|ZIP_LOCAL_HEADER|ZIP_LOCAL_DATA|ZIP_DESCRIPTOR|ZIP_ENTRY_COUNT|ZIP_ENTRY_METADATA|ZIP_DEFLATE|ZIP_INFLATE_BOUND|ZIP_DEFLATE_TRAILING|ZIP_CRC|UNSIGNED_PROOF|SIGNED_CERT_OR_SCHEME|INVALID_PROPERTIES|INVALID_INVOCATION|INVALID_PIN|ROOTS_NOT_SEPARATE|INVALID_OUTPUT_OR_INPUT|TOOL_VERSION|TOOL_ROOT_OVERLAP|TOOL_ESCAPE|JDK_MISMATCH|TOOL_DIGEST|INPUT_DIGEST|INPUT_CHANGED|KEY_DIRECTORY_ESCAPE|PROPERTIES_ESCAPE|KEYSTORE_ESCAPE|PASSWORD_INPUT_LIMIT|SIGN_FAILED|OUTPUT_ESCAPE|OUTPUT_EXISTS|OUTPUT_CHANGED|LOCAL_SIGNER_ERROR|CHILD_CLEANUP_UNCONFIRMED|CONSOLE_HOST_PIN|CONSOLE_HOST_RESIDUAL|SCRATCH_UNSAFE|SCRATCH_UNKNOWN|SCRATCH_CLEANUP_FAILED|UNCLASSIFIED)$' -or
                $line -cmatch '^QA_LOCAL_SIGNER_HELPER_PHASE=(INVENTORY|STOVE)_(INVOCATION|PATHS|TOOL_PINS|INPUT_PIN|ZIP_STRUCTURE|PRE_IDENTITY|PRE_ALIGNMENT|PRE_UNSIGNED|OWNER_CONFIG|SIGN|POST_IDENTITY|POST_ALIGNMENT|POST_VERIFY|OUTPUT|SCRATCH_CLEANUP|UNCLASSIFIED)$' -or
                $line -cmatch '^QA_LOCAL_SIGNER_HELPER_CLEANUP=(INVENTORY|STOVE)_(NOT_CREATED|REMOVED|PRESERVED_UNKNOWN|PRESERVED_UNSAFE|UNCONFIRMED_CHILD|DELETE_FAILED|UNCLASSIFIED)$' -or
                $line -cmatch '^QA_LOCAL_SIGNER_HELPER_SCRATCH_SHAPE=(INVENTORY|STOVE)_(NOT_INSPECTED|EMPTY|TEMP_ONLY|KNOWN_JVM_ONLY|TEMP_AND_KNOWN_JVM|OTHER|OTHER_FILE|OTHER_DIRECTORY|PERF_NAME_OTHER|JVM_ENTRY_UNOWNED|UNSAFE|UNCLASSIFIED)$') {
                Write-Output $line
            }
        }
        # On a failed synthetic process-control gate, no blanket cleanup of a
        # directory with potentially live children; the ephemeral runner ends.
        $canCleanup = $false
        throw 'FIXTURE_HOLD'
    }
    for ($i = 0; $i -lt $expected.Count; $i++) {
        $valid = if ($expected[$i] -ceq '__INVENTORY_SHAPE__') {
            $actual[$i] -cmatch '^QA_LOCAL_SIGNER_HELPER_SCRATCH_SHAPE=INVENTORY_(EMPTY|KNOWN_JVM_ONLY)$'
        } elseif ($expected[$i] -ceq '__STOVE_SHAPE__') {
            $actual[$i] -cmatch '^QA_LOCAL_SIGNER_HELPER_SCRATCH_SHAPE=STOVE_(EMPTY|KNOWN_JVM_ONLY)$'
        } else { $actual[$i] -ceq $expected[$i] }
        if (-not $valid) { $canCleanup = $false; throw 'MARKER_ORDER' }
    }
    foreach ($line in $actual) { Write-Output $line }
    $passed = $true
} catch {
    Write-Output "QA_LOCAL_SIGNER_HOLD_STAGE=$stage"
    if ($stage -ceq 'JAVAC_WRAPPER' -or $stage -ceq 'FIXTURE_WRAPPER') {
        Write-Output "QA_LOCAL_SIGNER_WRAPPER_STAGE=$script:privateStage"
    }
    Write-Output 'QA_LOCAL_SIGNER_GATE=HOLD'
} finally {
    if ($root -and $canCleanup) {
        try {
            $resolved = (Resolve-Path -LiteralPath $root).Path
            $parent = [IO.Path]::GetDirectoryName($resolved)
            if ($resolved -cne $root -or $parent -cne $temp -or
                [IO.Path]::GetFileName($resolved) -cnotmatch '^next-signer-synthetic-[a-f0-9]{32}$') {
                throw 'CLEANUP_SCOPE'
            }
            $reparse = @(Get-ChildItem -LiteralPath $resolved -Force -Recurse |
                Where-Object { ($_.Attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0 })
            if ($reparse.Count -ne 0) { throw 'REPARSE_IN_FIXTURE' }
            Remove-Item -LiteralPath $resolved -Recurse -Force
            if (Test-Path -LiteralPath $resolved) { throw 'CLEANUP_INCOMPLETE' }
            Write-Output 'QA_LOCAL_SIGNER_FIXTURE_CLEANUP=PASS'
        } catch {
            $passed = $false
            Write-Output 'QA_LOCAL_SIGNER_FIXTURE_CLEANUP=HOLD'
        }
    } elseif ($root) {
        $passed = $false
        Write-Output 'QA_LOCAL_SIGNER_FIXTURE_CLEANUP=UNCONFIRMED'
    }
}
if (-not $passed) { exit 2 }
Write-Output 'QA_LOCAL_SIGNER_GATE=PASS'
