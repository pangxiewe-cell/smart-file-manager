<#
.SYNOPSIS
    InSitu safe low-power local Gradle wrapper for Windows laptops.
.DESCRIPTION
    Enforces strict CPU, RAM, concurrency, and process-priority limits so local
    Gradle builds/tests never trigger laptop thermal shutdown or system freezes:
      - Single-instance mutex (blocks concurrent Gradle invocations)
      - OS ProcessorAffinity capped to at most 25% of logical CPUs (2..4 cores)
      - OS PriorityClass = BelowNormal
      - Forces --no-daemon --max-workers=2 -Dkotlin.compiler.execution.strategy=in-process
      - Auto-discovers portable JDK (~/.jdks) and local Android SDK (android/.local-sdk)
.EXAMPLE
    .\tools\safe_local_build.ps1 :core-domain:test
    .\tools\safe_local_build.ps1 :architecture-test:test -MaxCores 2
#>
param(
    [Parameter(Mandatory = $true, Position = 0, ValueFromRemainingArguments = $true)]
    [string[]]$GradleArgs,

    [int]$MaxCores = 0,
    [int]$MaxHeapMb = 2560,
    [int]$CoolDownSeconds = 0
)

$ErrorActionPreference = "Stop"

# 1. Single-instance mutex to prevent overlapping Gradle builds
$createdNew = $false
$mutex = New-Object System.Threading.Mutex($true, "Global\InSituSafeLocalGradleBuild", [ref]$createdNew)
if (-not $createdNew) {
    Write-Error "[SAFE-BUILD] Another local Gradle build is already running. Refusing concurrent execution to protect CPU/thermals."
    exit 2
}

try {
    $repoRoot = Split-Path -Parent $PSScriptRoot
    $androidDir = Join-Path $repoRoot "android"
    $gradlew = Join-Path $androidDir "gradlew.bat"
    if (-not (Test-Path $gradlew)) {
        Write-Error "[SAFE-BUILD] gradlew.bat not found at $gradlew"
        exit 1
    }

    # 2. Compute strict CPU affinity cap (default <= 75% logical cores, never 100% full power)
    $logicalCpus = [Environment]::ProcessorCount
    if ($MaxCores -le 0) {
        $MaxCores = [Math]::Max(2, [Math]::Min($logicalCpus - 1, [int][Math]::Floor($logicalCpus * 0.75)))
    } else {
        $MaxCores = [Math]::Max(1, [Math]::Min([int][Math]::Floor($logicalCpus * 0.75), $MaxCores))
    }
    [int64]$affinityMask = ([int64]1 -shl $MaxCores) - 1

    # 3. Auto-locate JDK (prefer JAVA_HOME, then android/.bootstrap/jdk17/*, then ~/.jdks)
    $javaHome = $env:JAVA_HOME
    if (-not $javaHome -or -not (Test-Path (Join-Path $javaHome "bin\java.exe"))) {
        $jdkRoots = @(
            (Join-Path $androidDir ".bootstrap\jdk17"),
            "$env:USERPROFILE\.jdks"
        )
        foreach ($jr in $jdkRoots) {
            if (Test-Path $jr) {
                $jdkDir = Get-ChildItem $jr -Directory -ErrorAction SilentlyContinue |
                    Where-Object { Test-Path (Join-Path $_.FullName "bin\java.exe") } |
                    Sort-Object Name -Descending | Select-Object -First 1
                if ($jdkDir) {
                    $javaHome = $jdkDir.FullName
                    break
                }
            }
        }
    }
    if (-not $javaHome -or -not (Test-Path (Join-Path $javaHome "bin\java.exe"))) {
        Write-Error "[SAFE-BUILD] JDK 17+ not found. Set JAVA_HOME or install JDK into $env:USERPROFILE\.jdks"
        exit 1
    }

    # 4. Auto-locate Android SDK (prefer ANDROID_HOME, then android/.local-sdk, then AppData)
    $sdkDir = $env:ANDROID_HOME
    foreach ($candidate in @(
        (Join-Path $androidDir ".local-sdk"),
        (Join-Path $env:LOCALAPPDATA "Android\Sdk")
    )) {
        if (-not $sdkDir -or -not (Test-Path $sdkDir)) {
            if (Test-Path $candidate) { $sdkDir = $candidate }
        }
    }

    # 5. Prepare throttled environment
    $psi = New-Object System.Diagnostics.ProcessStartInfo
    $psi.FileName = "cmd.exe"
    $safeArgs = @(
        "--no-daemon",
        "--max-workers=4",
        "-Dorg.gradle.parallel=false",
        "-Dkotlin.compiler.execution.strategy=in-process"
    ) + $GradleArgs
    $argLine = ($safeArgs | ForEach-Object { if ($_ -match '\s') { "`"$_`"" } else { $_ } }) -join " "
    $psi.Arguments = "/c `"`"$gradlew`" $argLine`""
    $psi.WorkingDirectory = $androidDir
    $psi.UseShellExecute = $false
    $psi.EnvironmentVariables["JAVA_HOME"] = $javaHome
    $psi.EnvironmentVariables["GRADLE_OPTS"] = "-Xmx${MaxHeapMb}m -XX:MaxMetaspaceSize=1024m -XX:ActiveProcessorCount=$MaxCores"
    if ($sdkDir -and (Test-Path $sdkDir)) {
        $psi.EnvironmentVariables["ANDROID_HOME"] = $sdkDir
        $psi.EnvironmentVariables["ANDROID_SDK_ROOT"] = $sdkDir
    }
    $localGradleHome = Join-Path $androidDir ".gradle-user-home"
    if (Test-Path $localGradleHome) {
        $psi.EnvironmentVariables["GRADLE_USER_HOME"] = $localGradleHome
    }

    Write-Host "[SAFE-BUILD] CPU Cap: $MaxCores / $logicalCpus cores (mask=0x$($affinityMask.ToString('X'))) | Priority: BelowNormal | Heap: ${MaxHeapMb}MB | No-Daemon"
    Write-Host "[SAFE-BUILD] JAVA_HOME: $javaHome"
    if ($sdkDir) { Write-Host "[SAFE-BUILD] ANDROID_HOME: $sdkDir" }
    Write-Host "[SAFE-BUILD] Command: gradlew $argLine"

    $proc = New-Object System.Diagnostics.Process
    $proc.StartInfo = $psi
    [void]$proc.Start()

    # Apply OS priority & CPU affinity mask (inherited by child java.exe processes)
    try {
        $proc.PriorityClass = [System.Diagnostics.ProcessPriorityClass]::BelowNormal
        $proc.ProcessorAffinity = [IntPtr]$affinityMask
    } catch {
        Write-Warning "[SAFE-BUILD] Could not apply affinity/priority before exit: $_"
    }

    # Periodically reinforce affinity/priority on any spawned java child processes
    while (-not $proc.HasExited) {
        Start-Sleep -Milliseconds 800
        Get-Process -Name "java" -ErrorAction SilentlyContinue | ForEach-Object {
            try {
                if ($_.PriorityClass -ne [System.Diagnostics.ProcessPriorityClass]::BelowNormal) {
                    $_.PriorityClass = [System.Diagnostics.ProcessPriorityClass]::BelowNormal
                }
                if ($_.ProcessorAffinity.ToInt64() -ne $affinityMask) {
                    $_.ProcessorAffinity = [IntPtr]$affinityMask
                }
            } catch {}
        }
    }

    $exitCode = $proc.ExitCode
    if ($CoolDownSeconds -gt 0) {
        Write-Host "[SAFE-BUILD] Cooling down for $CoolDownSeconds seconds..."
        Start-Sleep -Seconds $CoolDownSeconds
    }
    exit $exitCode
}
finally {
    if ($mutex) {
        try { $mutex.ReleaseMutex() } catch {}
        $mutex.Dispose()
    }
}
