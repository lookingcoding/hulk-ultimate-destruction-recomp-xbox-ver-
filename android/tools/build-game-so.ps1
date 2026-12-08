#Requires -Version 5.1
<#
.SYNOPSIS
    Builds the recompiled Hulk image for arm64-v8a as the shared library the APK ships.

.DESCRIPTION
    Android 10 (API 29) and later refuse to exec, and to dlopen, a file the app wrote itself, so the game's code cannot
    be built on the device: no clang, lld or xbe_recomp can run there, and a library they produced could not be loaded
    if they did (android/README.md). This script is that desktop step.

    It runs xbe_recomp over config/game.toml (EU) or config/game_usa.toml (USA) exactly as the desktop build does, so
    the generated C++ is the same, then compiles it for aarch64-linux-android29 with the NDK's clang and links it into
    android/app/src/main/jniLibs/arm64-v8a/libHulkRecompiled.so (or ...USA.so). The APK packages that file as
    lib/arm64-v8a/..., where runtime/app/game_code.cpp dlopens it by name.

    The flags match the desktop's game-code DLL: no C or C++ library (-nostdinc -nostdinc++), the SDK's freestanding
    headers in their place, signed char (the guest and the code written for it assume x86's), and no strict aliasing.
    Two things differ because the image is an ELF shared object, not a Windows DLL:

      * -fPIC, so the image can be loaded at any address the Android linker picks;
      * -Wl,-z,max-page-size=16384, so the segments stay usable on 16 KB-page devices (Android 15 and later) while
        still loading on 4 KB ones.

    cpu/dispatch.cpp finds the image's tables with dlsym, by name, in the dynamic symbol table. The generated file
    declares them as namespace-scope consts, which C++ gives internal linkage (so they are neither exported nor even
    emitted when nothing references them), so it is compiled with -include of a small header this script writes that
    declares them extern first: a later definition in the same translation unit then has external linkage.

.PARAMETER Region
    eu (the default) for config/game.toml → libHulkRecompiled.so, usa for config/game_usa.toml →
    libHulkRecompiledUSA.so. The library name is what the loader looks for (GameInfo::images), so it is not optional.

.PARAMETER Ndk
    The Android NDK to build with. Default: $env:ANDROID_NDK_HOME, then $env:ANDROID_NDK_LATEST_HOME, then
    $env:ANDROID_HOME/ndk/<newest>, then D:\N\android-ndk-r27c. r26 or later: the script uses llvm-readelf to check
    what it built.

.PARAMETER Jobs
    Files compiled at once. Default: the number of logical processors.

.PARAMETER XbeRecomp
    The xbe_recomp to generate the image with. Only needed when there is nothing to reuse. Default: $env:XBE_RECOMP,
    then build/compiler/xbe_recomp(.exe), then the desktop build's
    D:\Projects\Build Cache\Hulk Recompiled\release\compiler\xbe_recomp.exe.

.PARAMETER GeneratedDir
    Reuse an image that is already generated instead of running xbe_recomp: a folder holding x86_func_mapping.cpp,
    x86_recomp_shared.h and x86_recomp.<n>.cpp (the desktop build's generated/game, or generated/game_usa). Without
    it, generated/<game> in the repository is used and generated from assets/ when it is missing or -Force is given.

.PARAMETER OutDir
    Where the library is written. Default: the APK's jniLibs/arm64-v8a folder.

.PARAMETER WorkDir
    Where objects, logs and the temporary folder go. Default: $env:HULK_ANDROID_WORK, then
    D:\Projects\Build Cache\Hulk Recompiled\android-arm64 (the desktop build's cache drive), then
    android/build/game-so. All of it is scratch: the script never writes to the repository besides generated/.

.PARAMETER Force
    Regenerate the image and recompile every file, instead of reusing generated/ and objects that are up to date.

.EXAMPLE
    ./android/tools/build-game-so.ps1                      # EU, regenerate from assets/ if needed

.EXAMPLE
    ./android/tools/build-game-so.ps1 -Region usa -Jobs 12

.EXAMPLE
    # the desktop build already generated the image: compile and link it, no xbe_recomp, no assets
    ./android/tools/build-game-so.ps1 -GeneratedDir 'D:\Projects\Build Cache\Hulk Recompiled\generated\game'
#>
param(
    [ValidateSet('eu', 'usa')][string]$Region = 'eu',
    [string]$Ndk = '',
    [int]$Jobs = 0,
    [string]$XbeRecomp = '',
    [string]$GeneratedDir = '',
    [string]$OutDir = '',
    [string]$WorkDir = '',
    [switch]$Force
)

$ErrorActionPreference = 'Stop'

$android = Split-Path -Parent $PSScriptRoot
$project = Split-Path -Parent $android
# the two releases are two images: their own config, their own generated folder, their own library name
$releases = @{
    eu  = @{ Config = 'config/game.toml'; Game = 'game'; Library = 'libHulkRecompiled.so' }
    usa = @{ Config = 'config/game_usa.toml'; Game = 'game_usa'; Library = 'libHulkRecompiledUSA.so' }
}
$release = $releases[$Region]
$configPath = Join-Path $project $release.Config
$library = $release.Library
if (-not (Test-Path -LiteralPath $configPath)) { throw "No $($release.Config) in $project" }

function Quote([string]$Value) {
    # CreateProcess parses one command line: a path with a space in it has to go in quotes
    if ($Value -match '[\s"]') { return '"' + ($Value -replace '(\\*)"', '$1$1\"') + '"' }
    return $Value
}

# Start-Process re-parses and drops the quotes around a path with a space in it (PowerShell 5.1), so the compiler is
# started through ProcessStartInfo with the command line built here. stderr is read asynchronously, which never
# blocks the child and keeps a failing compile's whole message; the log is written once it has exited.
function Start-Compiler([string[]]$Arguments, [string]$Log) {
    $start = New-Object System.Diagnostics.ProcessStartInfo
    $start.FileName = $cxx
    $start.Arguments = ($Arguments -join ' ')
    $start.UseShellExecute = $false
    $start.CreateNoWindow = $true
    $start.RedirectStandardOutput = $true
    $start.RedirectStandardError = $true
    $process = New-Object System.Diagnostics.Process
    $process.StartInfo = $start
    if (-not $process.Start()) { throw "could not start $cxx" }
    return [pscustomobject]@{
        Process = $process
        Error   = $process.StandardError.ReadToEndAsync()
        Output  = $process.StandardOutput.ReadToEndAsync()
        Log     = $Log
    }
}

function Find-Tool([string]$Folder, [string]$Name) {
    foreach ($extension in '.exe', '') {
        $path = Join-Path $Folder ($Name + $extension)
        if (Test-Path -LiteralPath $path) { return $path }
    }
    throw "$Name was not found in $Folder"
}

function Write-Step([string]$Text) { Write-Host "==> $Text" }

# All scratch goes to the build cache drive, never to a nearly full C: (the workstation rulebook), and the generated
# code is big enough that the user's temp folder is not the place for it either.
if (-not $WorkDir) {
    if ($env:HULK_ANDROID_WORK) { $WorkDir = $env:HULK_ANDROID_WORK }
    elseif (Test-Path -LiteralPath 'D:\Projects\Build Cache') { $WorkDir = 'D:\Projects\Build Cache\Hulk Recompiled\android-arm64' }
    else { $WorkDir = Join-Path $android 'build/game-so' }
}
$WorkDir = Join-Path $WorkDir $release.Game
$objDir = Join-Path $WorkDir 'obj'
$logDir = Join-Path $WorkDir 'log'
$env:TEMP = Join-Path $WorkDir 'tmp'
$env:TMP = $env:TEMP
New-Item -ItemType Directory -Force -Path $objDir, $logDir, $env:TEMP | Out-Null

if (-not $Jobs -or $Jobs -lt 1) { $Jobs = [Environment]::ProcessorCount }
if (-not $OutDir) { $OutDir = Join-Path $android 'app/src/main/jniLibs/arm64-v8a' }
$output = Join-Path $OutDir $library

# The NDK: whatever names it, the aarch64-linux-android29 clang driver and llvm-readelf are what this needs.
if (-not $Ndk) { $Ndk = $env:ANDROID_NDK_HOME }
if (-not $Ndk -and $env:ANDROID_NDK_LATEST_HOME) { $Ndk = $env:ANDROID_NDK_LATEST_HOME }
if (-not $Ndk -and $env:ANDROID_HOME -and (Test-Path -LiteralPath (Join-Path $env:ANDROID_HOME 'ndk'))) {
    $newest = Get-ChildItem (Join-Path $env:ANDROID_HOME 'ndk') -Directory | Sort-Object Name -Descending | Select-Object -First 1
    if ($newest) { $Ndk = $newest.FullName }
}
if (-not $Ndk -and (Test-Path -LiteralPath 'D:\N\android-ndk-r27c')) { $Ndk = 'D:\N\android-ndk-r27c' }
if (-not $Ndk) {
    throw 'No Android NDK: set ANDROID_NDK_HOME (or pass -Ndk) to the NDK folder that holds toolchains/llvm/prebuilt'
}
$prebuilt = Join-Path $Ndk 'toolchains/llvm/prebuilt'
if (-not (Test-Path -LiteralPath $prebuilt)) {
    throw "$Ndk is not an NDK: no toolchains/llvm/prebuilt in it"
}
$hostBin = Get-ChildItem $prebuilt -Directory | Where-Object { Test-Path -LiteralPath (Join-Path $_.FullName 'bin/clang++.exe') } |
    Select-Object -First 1
if (-not $hostBin) { throw "$prebuilt holds no windows-x86_64 style host folder with bin/clang++.exe" }
$bin = Join-Path $hostBin.FullName 'bin'
# the NDK's aarch64-linux-android29-clang++ is a script that adds --target=aarch64-linux-android29 and nothing else,
# so the driver is called directly: one process per file, and the same command line the script would have run
$cxx = Find-Tool $bin 'clang++'
$readelf = Find-Tool $bin 'llvm-readelf'
$target = '--target=aarch64-linux-android29'

# How the config partitions the image (config/game.toml: partitions = 128): that many x86_recomp.<n>.cpp files
$partitions = 0
$line = Select-String -LiteralPath $configPath -Pattern '^\s*partitions\s*=\s*(\d+)' | Select-Object -First 1
if ($line) { $partitions = [int]$line.Matches[0].Groups[1].Value }
if ($partitions -lt 1) { throw "$configPath sets no partitions = <count>" }

function Test-Image([string]$Folder) {
    if (-not (Test-Path -LiteralPath (Join-Path $Folder 'x86_func_mapping.cpp'))) { return $false }
    if (-not (Test-Path -LiteralPath (Join-Path $Folder 'x86_recomp_shared.h'))) { return $false }
    for ($i = 0; $i -lt $partitions; $i++) {
        if (-not (Test-Path -LiteralPath (Join-Path $Folder "x86_recomp.$i.cpp"))) { return $false }
    }
    return $true
}

# The image: the folder that was passed, else the repository's generated/<game> (what the desktop build writes, and
# build.bat's Stage=Generate writes again) — generated from the player's assets when it is not there yet.
if ($GeneratedDir) {
    $generated = (Resolve-Path -LiteralPath $GeneratedDir).Path
    if (-not (Test-Image $generated)) {
        throw "$generated is not a generated image for $($release.Config): x86_func_mapping.cpp, " +
              "x86_recomp_shared.h or one of its $partitions x86_recomp.<n>.cpp files is missing"
    }
} else {
    $generated = Join-Path $project "generated/$($release.Game)"
    if ($Force -or -not (Test-Image $generated)) {
        $recomp = $XbeRecomp
        if (-not $recomp) { $recomp = $env:XBE_RECOMP }
        if (-not $recomp) {
            foreach ($candidate in (Join-Path $project 'build/compiler/xbe_recomp.exe'),
                                    (Join-Path $project 'build/compiler/xbe_recomp'),
                                    'D:\Projects\Build Cache\Hulk Recompiled\release\compiler\xbe_recomp.exe') {
                if (Test-Path -LiteralPath $candidate) { $recomp = $candidate; break }
            }
        }
        if (-not $recomp -or -not (Test-Path -LiteralPath $recomp)) {
            throw "No image in $generated and no xbe_recomp to generate one. Run the desktop build once " +
                  '(tools/Build.ps1 -Stage Generate), or pass -XbeRecomp, or -GeneratedDir with an existing image'
        }
        Write-Step "Recompiling $($release.Config) into $generated"
        # xbe_recomp <config> [xbe] [out] --xdk <folder>: the same command the desktop build's generated/ comes from
        Push-Location $project
        try {
            & $recomp $configPath --xdk (Join-Path $project 'sdk/xdk')
            if ($LASTEXITCODE) { throw "$recomp failed with exit code $LASTEXITCODE" }
        } finally { Pop-Location }
        if (-not (Test-Image $generated)) { throw "$recomp produced no image in $generated" }
    }
}

# The tables the loader dlsyms out of the library. Declaring them extern here, before the generated file defines
# them, is what gives them external linkage: without it they are internal to x86_func_mapping.cpp's translation unit
# and clang drops them entirely, since nothing there uses them.
$tablesHeader = Join-Path $WorkDir 'hulk-android-tables.h'
$tablesHeaderText = @'
// Written by android/tools/build-game-so.ps1 and build-game-so.sh: force-included into x86_func_mapping.cpp.
//
// cpu/dispatch.cpp dlsyms the image tables out of the library by name, so they have to be global symbols with
// default visibility. The generated file declares them as namespace-scope consts, which C++ gives internal linkage;
// a preceding extern declaration in the same translation unit gives the definition external linkage instead.
#pragma once
#include "x86_recomp_shared.h"

extern const uint32_t X86CodeBase;
extern const uint32_t X86CodeEnd;
extern const uint32_t X86EntryPoint;
extern const X86FuncMapping X86FuncMappings[];
extern const uint32_t X86Continuations[];
'@
# rewritten only when it differs, so it does not make every object look stale on each run (the .sh writes the same
# text, with a trailing newline, so neither script invalidates the other's objects)
$currentHeader = ''
if (Test-Path -LiteralPath $tablesHeader) { $currentHeader = [IO.File]::ReadAllText($tablesHeader) }
if ($currentHeader.TrimEnd("`r", "`n") -ne $tablesHeaderText.TrimEnd("`r", "`n")) {
    [IO.File]::WriteAllText($tablesHeader, $tablesHeaderText + "`n")
}

$compileFlags = @(
    $target,
    '-O2', '-std=c++20',
    # the recompiled guest code and the host code written for it assume x86's signed char
    '-fsigned-char',
    '-fno-strict-aliasing',
    # a position-independent image, and every symbol visible: nothing here is linked against as a static library
    '-fPIC', '-fvisibility=default',
    # it links no C runtime and includes no system header: the SDK's freestanding ones stand in for the five it wants
    '-nostdinc', '-nostdinc++', '-w',
    '-I', (Quote (Join-Path $project 'sdk/runtime')),
    '-isystem', (Quote (Join-Path $project 'sdk/runtime/cpu/freestanding')),
    '-I', (Quote $generated)
)

# One job per translation unit, biggest first so the last wave is not one 2 MB partition on its own.
$mapping = Join-Path $generated 'x86_func_mapping.cpp'
if (-not (Test-Path -LiteralPath $mapping)) {
    # an image generator that writes the tables to their own file instead of x86_func_mapping.cpp
    $mapping = Join-Path $generated 'code_tables.cpp'
    if (-not (Test-Path -LiteralPath $mapping)) { throw "$generated has neither x86_func_mapping.cpp nor code_tables.cpp" }
}
$units = @()
$sources = @($mapping)
for ($i = 0; $i -lt $partitions; $i++) { $sources += Join-Path $generated "x86_recomp.$i.cpp" }
foreach ($source in $sources) {
    $stem = [IO.Path]::GetFileNameWithoutExtension($source)
    $units += [pscustomobject]@{
        Source  = $source
        Object  = Join-Path $objDir ($stem + '.o')
        Tables  = ($source -eq $mapping)
        Bytes   = (Get-Item -LiteralPath $source).Length
        Seconds = 0.0
    }
}
$units = $units | Sort-Object -Property Bytes -Descending

# An object is reused when it is newer than its source and the headers the generated code includes, so a full
# recompile only happens after xbe_recomp ran again, -Force, or a change to the SDK's cpu headers.
$dependencies = @($mapping, (Join-Path $generated 'x86_recomp_shared.h'),
                  (Join-Path $project 'sdk/runtime/cpu/x86_ops.h'),
                  (Join-Path $project 'sdk/runtime/cpu/x86_context.h'), $tablesHeader)
$newestDependency = $dependencies | ForEach-Object { (Get-Item -LiteralPath $_).LastWriteTimeUtc } |
    Sort-Object -Descending | Select-Object -First 1
$todo = @()
foreach ($job in $units) {
    $object = Get-Item -LiteralPath $job.Object -ErrorAction SilentlyContinue
    if (-not $Force -and $object -and $object.LastWriteTimeUtc -ge $newestDependency -and
        $object.LastWriteTimeUtc -ge (Get-Item -LiteralPath $job.Source).LastWriteTimeUtc) { continue }
    $todo += $job
}

Write-Step ("Compiling {0} of {1} files for aarch64, {2} at a time ({3})" -f $todo.Count, $units.Count, $Jobs, $release.Game)
if ($todo.Count -eq 0) { Write-Host "    every object is up to date" }

$running = @()
$next = 0
$done = 0
$failed = @()
$clock = [Diagnostics.Stopwatch]::StartNew()

# One translation unit: the same flags for every file, plus the tables header for the one that defines them, writing
# the object beside its final name so a half-written one never looks current.
function Start-Compile($Job) {
    $arguments = $compileFlags + @('-c', (Quote $Job.Source), '-o', (Quote ($Job.Object + '.tmp')))
    if ($Job.Tables) { $arguments += @('-include', (Quote $tablesHeader)) }
    $log = Join-Path $logDir (([IO.Path]::GetFileNameWithoutExtension($Job.Source)) + '.log')
    return Start-Compiler $arguments $log
}

while ($next -lt $todo.Count -or $running.Count) {
    while ($running.Count -lt $Jobs -and $next -lt $todo.Count) {
        $job = $todo[$next]
        $next++
        $compiler = Start-Compile $job
        $running += [pscustomobject]@{ Job = $job; Compiler = $compiler; Started = $clock.Elapsed.TotalSeconds }
    }
    $finished = $running | Where-Object { $_.Compiler.Process.HasExited } | Select-Object -First 1
    if (-not $finished) { Start-Sleep -Milliseconds 40; continue }
    $running = @($running | Where-Object { $_ -ne $finished })
    $job = $finished.Job
    $finished.Compiler.Process.WaitForExit()
    $message = $finished.Compiler.Error.Result
    if ($message) { Set-Content -LiteralPath $finished.Compiler.Log -Value $message }
    if ($finished.Compiler.Process.ExitCode -ne 0) {
        $failed += $job
        Write-Host ("    FAILED {0} (exit {1}); {2}" -f [IO.Path]::GetFileName($job.Source), $finished.Compiler.Process.ExitCode, $finished.Compiler.Log)
        continue
    }
    # an object is written beside its final name and moved there once whole
    Move-Item -LiteralPath ($job.Object + '.tmp') -Destination $job.Object -Force
    $done++
    $job.Seconds = $clock.Elapsed.TotalSeconds - $finished.Started
    Write-Host ("    [{0}/{1}] {2} ({3:N1}s)" -f $done, $todo.Count, [IO.Path]::GetFileName($job.Source), $job.Seconds)
}
if ($failed.Count) {
    # Every slot may be holding a megabyte of generated code at once, and this machine's memory is finite: a file that
    # ran the compiler out of memory compiles on its own. So the failures are retried one at a time, and only what
    # still fails is reported — a real error keeps its log either way.
    Write-Step ("Retrying {0} file(s) one at a time" -f $failed.Count)
    $broken = @()
    foreach ($job in $failed) {
        $compiler = Start-Compile $job
        $compiler.Process.WaitForExit()
        $message = $compiler.Error.Result
        if ($message) { Set-Content -LiteralPath $compiler.Log -Value $message }
        if ($compiler.Process.ExitCode -ne 0) {
            $broken += $compiler.Log
            Write-Host ("    STILL FAILING {0} (exit {1})" -f [IO.Path]::GetFileName($job.Source), $compiler.Process.ExitCode)
            continue
        }
        Move-Item -LiteralPath ($job.Object + '.tmp') -Destination $job.Object -Force
        $done++
        Write-Host ("    {0} compiled on its own" -f [IO.Path]::GetFileName($job.Source))
    }
    if ($broken.Count) {
        foreach ($log in $broken) {
            Write-Host "--- $log"
            Get-Content -LiteralPath $log -Tail 25 | ForEach-Object { Write-Host "    $_" }
        }
        throw "$($broken.Count) file(s) failed to compile: the flags no longer fit the generated code (see the logs above)"
    }
}

# Link. -shared has no entry point; --allow-shlib-undefined leaves the runtime's own symbols (x86_icall, the host's
# overrides) to be found when the library is loaded beside libmain.so, which is how the Windows DLL imports them too.
$objects = $units | ForEach-Object { Quote $_.Object }
$linkFlags = @(
    $target, '-shared', '-nostdlib++',
    "-Wl,-soname,$library",
    '-Wl,-z,max-page-size=16384',
    '-Wl,--allow-shlib-undefined'
)
New-Item -ItemType Directory -Force -Path $OutDir | Out-Null
$temporary = Join-Path $OutDir ($library + '.tmp')
Write-Step "Linking $library"
$linkLog = Join-Path $logDir 'link.log'
$linker = Start-Compiler ($linkFlags + $objects + @('-o', (Quote $temporary))) $linkLog
$linker.Process.WaitForExit()
$message = $linker.Error.Result
if ($message) { Set-Content -LiteralPath $linkLog -Value $message }
if ($linker.Process.ExitCode -ne 0) {
    Get-Content -LiteralPath $linkLog -Tail 40 | ForEach-Object { Write-Host "    $_" }
    Remove-Item -LiteralPath $temporary -Force -ErrorAction SilentlyContinue
    throw "Linking $library failed (exit $($linker.Process.ExitCode)); see $linkLog"
}
Move-Item -LiteralPath $temporary -Destination $output -Force

# What the APK's loader and cpu/dispatch.cpp require: an arm64 ELF shared object exporting the image's five tables.
# build-native.sh checks the same things on a library that is already in jniLibs.
Write-Step "Checking $output"
$header = & $readelf -h $output
if ($LASTEXITCODE) { throw "$readelf could not read $output" }
$elfClass = ($header | Select-String -Pattern '^\s*Class:\s*(\S+)').Matches[0].Groups[1].Value
$machine = ($header | Select-String -Pattern '^\s*Machine:\s*(.+)$').Matches[0].Groups[1].Value.Trim()
if ($elfClass -ne 'ELF64' -or $machine -ne 'AArch64') {
    throw "$library is $elfClass $machine, not an arm64-v8a library (ELF64 AArch64)"
}
$dynamic = & $readelf --dyn-syms --wide $output
foreach ($table in 'X86FuncMappings', 'X86Continuations', 'X86CodeBase', 'X86CodeEnd', 'X86EntryPoint') {
    $symbol = $dynamic | Select-String -Pattern "\s$table$" | Select-Object -First 1
    if (-not $symbol) { throw "${library} exports no $table`: dlsym would not find the image's tables" }
    if ($symbol.Line -match '\sUND\s') { throw "$library has $table as an undefined symbol" }
    if ($symbol.Line -notmatch '\sGLOBAL\s') { throw "$library has $table with the wrong binding: $($symbol.Line.Trim())" }
}
# a 16 KB-page device maps whole 16 KB segments: lld sets the LOAD alignment from max-page-size
$segments = & $readelf -l --wide $output
$alignments = ($segments | Select-String -Pattern '^\s*LOAD\s' | ForEach-Object {
    if ($_.Line -match '(0x[0-9a-fA-F]+)\s*$') { [Convert]::ToInt64($matches[1], 16) }
}) | Sort-Object -Unique
if ($alignments -and ($alignments | Measure-Object -Maximum).Maximum -lt 0x4000) {
    Write-Host "    warning: no LOAD segment is 16 KB aligned ($($alignments -join ', ')): 16 KB-page devices will refuse" -ForegroundColor Yellow
}
$needed = (& $readelf -d --wide $output | Select-String -Pattern '\(NEEDED\)' | ForEach-Object {
    if ($_.Line -match '\[([^\]]+)\]') { $matches[1] }
}) | Sort-Object -Unique
$neededText = 'nothing'
if ($needed) { $neededText = $needed -join ', ' }
$alignText = ($alignments | ForEach-Object { '0x{0:X}' -f $_ }) -join ', '
$hash = (Get-FileHash -LiteralPath $output -Algorithm SHA256).Hash.ToLowerInvariant()
$size = [math]::Round((Get-Item -LiteralPath $output).Length / 1MB, 1)
$minutes = [math]::Round($clock.Elapsed.TotalMinutes, 1)
Write-Host ''
Write-Host ("Game code: {0}" -f $output)
Write-Host ("    {0} AArch64, {1} MB, SHA-256 {2}" -f $elfClass, $size, $hash)
Write-Host ("    exports X86FuncMappings X86Continuations X86CodeBase X86CodeEnd X86EntryPoint")
Write-Host ("    needs {0}; LOAD alignment {1}" -f $neededText, $alignText)
Write-Host ("    compiled {0} file(s) in {1} min; objects and logs in {2}" -f $done, $minutes, $WorkDir)
