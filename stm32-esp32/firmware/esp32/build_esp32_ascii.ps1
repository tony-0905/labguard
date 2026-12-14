$ErrorActionPreference = "Stop"

$projectRoot = Split-Path -Parent $MyInvocation.MyCommand.Path
$idfInit = "G:\Espressif\idf_cmd_init.bat"
if (-not (Test-Path -LiteralPath $idfInit)) {
    throw "未找到 ESP-IDF 初始化脚本: $idfInit"
}

$asciiRoot = Join-Path $env:TEMP ("labguard_v2_esp32_" + [guid]::NewGuid().ToString("N"))
$outputRoot = Join-Path $projectRoot "build_output"
$ideBuildRoot = Join-Path $projectRoot "build_ide"
$ideConfigRoot = Join-Path $ideBuildRoot "config"

New-Item -ItemType Directory -Path $asciiRoot | Out-Null
try {
    Copy-Item -LiteralPath (Join-Path $projectRoot "CMakeLists.txt") -Destination $asciiRoot
    Copy-Item -LiteralPath (Join-Path $projectRoot "main") -Destination $asciiRoot -Recurse

    # 合并 sdkconfig.defaults 与可选的本地私密配置 sdkconfig.local（过滤注释行，避免 Windows GBK 下 kconfgen 编码报错）
    $defaultsSrc = Join-Path $projectRoot "sdkconfig.defaults"
    $localSrc = Join-Path $projectRoot "sdkconfig.local"
    $mergedDefaults = Join-Path $asciiRoot "sdkconfig.defaults"
    $lines = New-Object System.Collections.Generic.List[string]
    foreach ($line in (Get-Content -LiteralPath $defaultsSrc -Encoding UTF8)) {
        $trimmed = $line.Trim()
        if ($trimmed -and -not $trimmed.StartsWith("#")) {
            $lines.Add($trimmed)
        }
    }
    if (Test-Path -LiteralPath $localSrc) {
        Write-Host "检测到本地凭据配置 sdkconfig.local，自动合并构建..."
        foreach ($line in (Get-Content -LiteralPath $localSrc -Encoding UTF8)) {
            $trimmed = $line.Trim()
            if ($trimmed -and -not $trimmed.StartsWith("#")) {
                $lines.Add($trimmed)
            }
        }
    } else {
        Write-Warning "未找到 sdkconfig.local，当前使用占位符 Wi-Fi/MQTT 配置；烧录实机前请先复制 sdkconfig.local.example 为 sdkconfig.local 并填写凭据。"
    }
    [System.IO.File]::WriteAllText(
        $mergedDefaults,
        (($lines -join "`n") + "`n"),
        (New-Object System.Text.UTF8Encoding($false))
    )

    $env:PYTHONUTF8 = "1"
    $command = 'call "' + $idfInit + '" >nul && cd /d "' + $asciiRoot +
        '" && idf.py set-target esp32 && idf.py --no-ccache build'
    cmd.exe /d /c $command
    if ($LASTEXITCODE -ne 0) {
        throw "ESP-IDF 编译失败，退出码: $LASTEXITCODE"
    }

    New-Item -ItemType Directory -Force -Path $outputRoot, $ideConfigRoot | Out-Null
    Copy-Item -LiteralPath (Join-Path $asciiRoot "build\labguard_gateway.bin") -Destination $outputRoot -Force
    Copy-Item -LiteralPath (Join-Path $asciiRoot "build\bootloader\bootloader.bin") -Destination $outputRoot -Force
    Copy-Item -LiteralPath (Join-Path $asciiRoot "build\partition_table\partition-table.bin") -Destination $outputRoot -Force

    # 同步导出 sdkconfig.h 与路径重定向后的 compile_commands.json，彻底消除 IDE 头文件标红
    foreach ($cfg in @("sdkconfig.h", "sdkconfig.json")) {
        $cfgSrc = Join-Path $asciiRoot ("build\config\" + $cfg)
        if (Test-Path -LiteralPath $cfgSrc) {
            Copy-Item -LiteralPath $cfgSrc -Destination (Join-Path $ideConfigRoot $cfg) -Force
        }
    }

    $ccSrc = Join-Path $asciiRoot "build\compile_commands.json"
    if (Test-Path -LiteralPath $ccSrc) {
        $ccRaw = Get-Content -LiteralPath $ccSrc -Raw -Encoding UTF8
        $asciiFwd = $asciiRoot.Replace('\', '/')
        $asciiEsc = $asciiRoot.Replace('\', '\\')
        $projFwd = $projectRoot.Replace('\', '/')
        $projEsc = $projectRoot.Replace('\', '\\')

        # 将临时构建目录的 build/ 重定向到 build_ide/，源码目录重定向到真实工程目录
        $ccFixed = $ccRaw
        $ccFixed = $ccFixed.Replace("$asciiFwd/build", "$projFwd/build_ide")
        $ccFixed = $ccFixed.Replace("$asciiEsc\\build", "$projEsc\\build_ide")
        $ccFixed = $ccFixed.Replace($asciiFwd, $projFwd)
        $ccFixed = $ccFixed.Replace($asciiEsc, $projEsc)

        [System.IO.File]::WriteAllText(
            (Join-Path $ideBuildRoot "compile_commands.json"),
            $ccFixed,
            (New-Object System.Text.UTF8Encoding($false))
        )
    }

    Write-Host "ESP32 固件构建成功，镜像已输出至: $outputRoot"
    Write-Host "IDE 智能提示索引已更新: $(Join-Path $ideBuildRoot 'compile_commands.json')"
}
finally {
    if (Test-Path -LiteralPath $asciiRoot) {
        try {
            Remove-Item -LiteralPath $asciiRoot -Recurse -Force -ErrorAction Stop
        }
        catch {
            Write-Warning "临时构建目录未能自动清理: $asciiRoot"
        }
    }
}
