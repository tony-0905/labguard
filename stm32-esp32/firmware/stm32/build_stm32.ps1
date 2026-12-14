param(
    [string]$KeilRoot = "G:\Keil5"
)

$ErrorActionPreference = "Stop"
$projectRoot = Split-Path -Parent $MyInvocation.MyCommand.Path
$uv4 = Join-Path $KeilRoot "UV4\UV4.exe"
$fromElf = Join-Path $KeilRoot "ARM\ARMCC\bin\fromelf.exe"

foreach ($tool in @($uv4, $fromElf)) {
    if (-not (Test-Path -LiteralPath $tool)) {
        throw "未找到 Keil 工具链文件: $tool"
    }
}

# 若路径包含中文字符，自动复制到 ASCII 临时目录构建，保证 ARMCC/UV4 稳定零异常
$hasNonAscii = $projectRoot -match '[^\x00-\x7F]'
$workRoot = $projectRoot
$tempRoot = $null
if ($hasNonAscii) {
    $tempRoot = Join-Path $env:TEMP ("labguard_v2_stm32_" + [guid]::NewGuid().ToString("N"))
    New-Item -ItemType Directory -Path $tempRoot | Out-Null
    foreach ($item in @("Start", "Library", "System", "Hardware", "App", "User", "portable_core", "Project.uvprojx", "Project.uvoptx")) {
        $srcItem = Join-Path $projectRoot $item
        if (Test-Path -LiteralPath $srcItem) {
            Copy-Item -LiteralPath $srcItem -Destination $tempRoot -Recurse -Force
        }
    }
    $workRoot = $tempRoot
}

try {
    $projectFile = Join-Path $workRoot "Project.uvprojx"
    $logFile = Join-Path $workRoot "keil_build.log"
    $axfFile = Join-Path $workRoot "Objects\LabGuard_STM32.axf"
    $binFile = Join-Path $workRoot "Objects\LabGuard_STM32.bin"

    $build = Start-Process -FilePath $uv4 `
        -ArgumentList @("-b", $projectFile, "-j0", "-o", $logFile) `
        -WindowStyle Hidden -Wait -PassThru

    if (Test-Path -LiteralPath $logFile) {
        Copy-Item -LiteralPath $logFile -Destination (Join-Path $projectRoot "keil_build.log") -Force -ErrorAction SilentlyContinue
    }
    if ($build.ExitCode -ne 0) {
        if (Test-Path -LiteralPath $logFile) {
            Get-Content -LiteralPath $logFile
        }
        throw "Keil 编译失败，退出码: $($build.ExitCode)"
    }
    if (-not (Test-Path -LiteralPath $axfFile)) {
        throw "未生成目标文件: $axfFile"
    }

    & $fromElf --bin $axfFile --output $binFile
    if ($LASTEXITCODE -ne 0) {
        throw "fromelf 生成 bin 失败，退出码: $LASTEXITCODE"
    }

    if ($null -ne $tempRoot) {
        New-Item -ItemType Directory -Force -Path (Join-Path $projectRoot "Objects"), (Join-Path $projectRoot "Listings") | Out-Null
        Copy-Item -LiteralPath $axfFile -Destination (Join-Path $projectRoot "Objects\LabGuard_STM32.axf") -Force
        Copy-Item -LiteralPath $binFile -Destination (Join-Path $projectRoot "Objects\LabGuard_STM32.bin") -Force
        $mapSrc = Join-Path $workRoot "Listings\LabGuard_STM32.map"
        if (Test-Path -LiteralPath $mapSrc) {
            Copy-Item -LiteralPath $mapSrc -Destination (Join-Path $projectRoot "Listings\LabGuard_STM32.map") -Force
        }
    }

    Get-Content -LiteralPath (Join-Path $projectRoot "keil_build.log") | Select-Object -Last 10
    Write-Host "STM32 固件构建成功: $(Join-Path $projectRoot 'Objects\LabGuard_STM32.bin')"
}
finally {
    if ($null -ne $tempRoot -and (Test-Path -LiteralPath $tempRoot)) {
        Remove-Item -LiteralPath $tempRoot -Recurse -Force -ErrorAction SilentlyContinue
    }
}
