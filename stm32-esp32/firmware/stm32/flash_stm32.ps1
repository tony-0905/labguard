param(
    [string]$StLinkCli = "G:\ST-LINK Utility\ST-LINK_CLI.exe",
    [switch]$SkipBuild
)

$ErrorActionPreference = "Stop"
$projectRoot = Split-Path -Parent $MyInvocation.MyCommand.Path
$binFile = Join-Path $projectRoot "Objects\LabGuard_STM32.bin"

if (-not (Test-Path -LiteralPath $StLinkCli)) {
    throw "未找到 ST-LINK_CLI.exe: $StLinkCli"
}
if (-not $SkipBuild) {
    & (Join-Path $projectRoot "build_stm32.ps1")
}
if (-not (Test-Path -LiteralPath $binFile)) {
    throw "未找到固件二进制文件: $binFile"
}

& $StLinkCli -c SWD HOTPLUG -P $binFile 0x08000000 `
    -V after_programming -CmpFile $binFile 0x08000000 `
    -Rst -Run -Q
if ($LASTEXITCODE -ne 0) {
    throw "ST-LINK 烧录或校验失败，退出码: $LASTEXITCODE"
}
Write-Host "STM32 烧录、回读校验与复位启动完成。"
