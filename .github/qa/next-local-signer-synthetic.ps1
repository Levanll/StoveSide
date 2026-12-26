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
        '699068d44901d484866466c42e42b921b7a8c9884be222a1112ab5a26d8a1929') {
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
    $run = Run-Private $java @('-cp',$build,'NextSignerSyntheticQA',$source,$root,$tools,$build) $root 720000
    $stage = 'FIXTURE_RESULT'
    $actual = @($run.Out -split '\r?\n' | Where-Object { $_ -ne '' })
    $expected = @(
        'QA_LOCAL_SIGNER_INVENTORY_SYNTHETIC_SIGNED=PASS',
        'QA_LOCAL_SIGNER_STOVE_SYNTHETIC_SIGNED=PASS',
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
            if ($expected -ccontains $line -or $line -cmatch '^QA_LOCAL_SIGNER_HOLD=[A-Z_]{1,50}$') {
                Write-Output $line
            }
        }
        # On a failed synthetic process-control gate, no blanket cleanup of a
        # directory with potentially live children; the ephemeral runner ends.
        $canCleanup = $false
        throw 'FIXTURE_HOLD'
    }
    for ($i = 0; $i -lt $expected.Count; $i++) {
        if ($actual[$i] -cne $expected[$i]) { $canCleanup = $false; throw 'MARKER_ORDER' }
    }
    foreach ($line in $expected) { Write-Output $line }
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
