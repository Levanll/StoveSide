$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
[Console]::OutputEncoding = [Text.UTF8Encoding]::new()
$root = $null
$canCleanup = $true
$passed = $false
function Run-Private([string]$exe,[string[]]$argv,[string]$cwd,[int]$milliseconds) {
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
        if (-not $p.Start()) { throw 'PROCESS_START' }
        $outTask = $p.StandardOutput.ReadToEndAsync()
        $errTask = $p.StandardError.ReadToEndAsync()
        if (-not $p.WaitForExit($milliseconds)) {
            $script:canCleanup = $false
            if (-not $p.HasExited) { $p.Kill(); [void]$p.WaitForExit(5000) }
            throw 'PROCESS_TIMEOUT'
        }
        if (-not $outTask.Wait(5000) -or -not $errTask.Wait(5000)) {
            $script:canCleanup = $false
            throw 'PIPE_TIMEOUT'
        }
        $out = $outTask.Result
        $err = $errTask.Result
        if ($out.Length -gt 100000 -or $err.Length -gt 100000) { throw 'CAPTURE_CAP' }
        return @{ Exit = $p.ExitCode; Out = $out; Err = $err }
    } finally { $p.Dispose() }
}
try {
    $source = (Resolve-Path -LiteralPath $env:GITHUB_WORKSPACE).Path
    $temp = (Resolve-Path -LiteralPath $env:RUNNER_TEMP).Path
    $jdk = (Resolve-Path -LiteralPath $env:JAVA_HOME).Path
    $sdk = if ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT } else { $env:ANDROID_HOME }
    if (-not $sdk) { throw 'SDK_MISSING' }
    $tools = (Resolve-Path -LiteralPath (Join-Path $sdk 'build-tools\34.0.0')).Path
    $java = Join-Path $jdk 'bin\java.exe'
    $javac = Join-Path $jdk 'bin\javac.exe'
    foreach ($p in @($java,$javac,(Join-Path $tools 'aapt.exe'),(Join-Path $tools 'zipalign.exe'),
           (Join-Path $tools 'lib\apksigner.jar'),(Join-Path $sdk 'platforms\android-34\android.jar'))) {
        if (-not (Test-Path -LiteralPath $p -PathType Leaf)) { throw 'TOOL_MISSING' }
    }
    $root = Join-Path $temp ('next-signer-synthetic-' + [Guid]::NewGuid().ToString('N'))
    if (Test-Path -LiteralPath $root) { throw 'ROOT_EXISTS' }
    [void](New-Item -ItemType Directory -Path $root)
    $root = (Resolve-Path -LiteralPath $root).Path
    $build = Join-Path $root 'classes'
    [void](New-Item -ItemType Directory -Path $build)
    $helper = Join-Path $source '.github\qa\NextLocalSigner.java'
    $fixture = Join-Path $source '.github\qa\NextSignerSyntheticQA.java'
    if ((Get-FileHash -LiteralPath $helper -Algorithm SHA256).Hash.ToLowerInvariant() -ne
        '699068d44901d484866466c42e42b921b7a8c9884be222a1112ab5a26d8a1929') {
        throw 'HELPER_DIGEST'
    }
    $compile = Run-Private $javac @('-encoding','UTF-8','--release','17','-d',$build,$helper,$fixture) $root 60000
    if ($compile.Exit -ne 0 -or $compile.Out.Trim() -ne '' -or $compile.Err.Trim() -ne '') {
        throw 'COMPILE_HOLD'
    }
    Write-Output 'QA_LOCAL_SIGNER_JAVAC17=PASS'
    $run = Run-Private $java @('-cp',$build,'NextSignerSyntheticQA',$source,$root,$tools,$build) $root 720000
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
