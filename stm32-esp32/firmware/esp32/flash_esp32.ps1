param(
    [string]$Port
)

$ErrorActionPreference = "Stop"
$projectRoot = Split-Path -Parent $MyInvocation.MyCommand.Path
$outputRoot = Join-Path $projectRoot "build_output"
$idfPython = "G:\Espressif\python_env\idf5.1_py3.11_env\Scripts\python.exe"
$esptoolScript = "G:\Espressif\frameworks\esp-idf-v5.1.2\components\esptool_py\esptool\esptool.py"

$files = @(
    (Join-Path $outputRoot "bootloader.bin"),
    (Join-Path $outputRoot "partition-table.bin"),
    (Join-Path $outputRoot "labguard_gateway.bin")
)
foreach ($file in $files) {
    if (-not (Test-Path -LiteralPath $file)) {
        throw "缺少固件镜像，请先运行 Build.cmd: $file"
    }
}
if (-not (Test-Path -LiteralPath $idfPython)) {
    throw "未找到 ESP-IDF Python: $idfPython"
}
if (-not (Test-Path -LiteralPath $esptoolScript)) {
    throw "未找到 esptool.py: $esptoolScript"
}

if ([string]::IsNullOrWhiteSpace($Port)) {
    $detectedPorts = @([System.IO.Ports.SerialPort]::GetPortNames() | Sort-Object)
    if ($detectedPorts.Count -eq 0) {
        throw "未检测到可用串口，请插入 ESP32 USB 线并确认已安装 CH340/CP210x 驱动。"
    }
    if ($detectedPorts.Count -gt 1) {
        throw "检测到多个串口 ($($detectedPorts -join ', '))，请显式传入 -Port COMx。"
    }
    $Port = $detectedPorts[0]
}

Write-Host "使用串口烧录 ESP32: $Port"
$baudCandidates = @("460800", "115200", "115200")

$exitCode = 1
for ($attempt = 1; $attempt -le 3; $attempt++) {
    $baud = $baudCandidates[$attempt - 1]
    if ($attempt -gt 1) {
        Write-Warning "串口重试中（波特率 $baud），2 秒后第 $attempt/3 次尝试..."
        Start-Sleep -Seconds 2
    }
    $arguments = @(
        "-p", $Port,
        "-b", $baud,
        "--before", "default_reset",
        "--after", "hard_reset",
        "--chip", "esp32",
        "write_flash",
        "--flash_mode", "dio",
        "--flash_size", "2MB",
        "--flash_freq", "40m",
        "0x1000", $files[0],
        "0x8000", $files[1],
        "0x10000", $files[2]
    )
    & $idfPython $esptoolScript @arguments
    $exitCode = $LASTEXITCODE
    if ($exitCode -eq 0) {
        break
    }
}
if ($exitCode -ne 0) {
    throw "烧录失败，退出码: $exitCode"
}
Write-Host "ESP32 固件烧录完成。"
