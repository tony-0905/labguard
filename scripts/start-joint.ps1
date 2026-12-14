param([switch]$Elevated)

$ErrorActionPreference = 'Continue'
# scripts 目录的上一级就是项目根，避免在脚本里硬编码中文路径
$root = Split-Path -Parent $PSScriptRoot
$log = Join-Path $root 'start-joint.log'
function L($m) {
    $line = "$(Get-Date -Format 'HH:mm:ss') $m"
    Add-Content -Path $log -Value $line -Encoding UTF8
    Write-Host $line
}

Set-Content -Path $log -Value "=== start-joint $(Get-Date -Format 'yyyy-MM-dd HH:mm:ss') ===" -Encoding UTF8

# 自动提权（端口映射需要管理员）
$identity = [Security.Principal.WindowsIdentity]::GetCurrent()
$principal = New-Object Security.Principal.WindowsPrincipal($identity)
if (-not $principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) {
    Start-Process powershell.exe -Verb RunAs -ArgumentList @(
        '-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', $PSCommandPath, '-Elevated'
    ) | Out-Null
    Write-Host '已请求管理员权限，请在弹窗点“是”...'
    exit
}

L 'admin ok'

# 1. 端口映射
$conf = 'C:\ProgramData\VMware\vmnetnat.conf'
if (Test-Path $conf) {
    $lines = Get-Content $conf
    $filtered = $lines | Where-Object { $_ -notmatch '^\s*1883\s*=\s*192\.168\.100\.101:1883\s*$' }
    if ($filtered.Count -ne $lines.Count) {
        Set-Content -Path $conf -Value $filtered -Encoding ASCII
        Restart-Service 'VMware NAT Service' -Force -ErrorAction SilentlyContinue
        L 'removed conflicting vmnetnat 1883 rule'
    }
}
netsh interface portproxy delete v4tov4 listenport=1883 listenaddress=0.0.0.0 | Out-Null
netsh interface portproxy add v4tov4 listenport=1883 listenaddress=0.0.0.0 connectport=1883 connectaddress=192.168.100.101 | Out-Null
Set-Service iphlpsvc -StartupType Automatic -ErrorAction SilentlyContinue
Restart-Service iphlpsvc -Force -ErrorAction SilentlyContinue
Start-Sleep -Seconds 1
foreach ($rule in @(
        @{ Name = 'LabGuard MQTT 1883'; Port = 1883 },
        @{ Name = 'LabGuard Edge API 8080'; Port = 8080 })) {
    Get-NetFirewallRule -DisplayName $rule.Name -ErrorAction SilentlyContinue | Remove-NetFirewallRule -ErrorAction SilentlyContinue
    New-NetFirewallRule -DisplayName $rule.Name -Direction Inbound -Protocol TCP -LocalPort $rule.Port -Action Allow -Profile Any | Out-Null
}
$listen = Get-NetTCPConnection -State Listen -LocalPort 1883 -ErrorAction SilentlyContinue
if ($listen) { L "portproxy ok: 0.0.0.0:1883 -> 192.168.100.101:1883" } else { L 'WARN: 1883 not listening' }

# 2. 停旧服务
Get-CimInstance Win32_Process -Filter "Name='java.exe'" | Where-Object { $_.CommandLine -like '*labguard-edge*' } | ForEach-Object { Stop-Process -Id $_.ProcessId -Force; L "stopped edge $($_.ProcessId)" }
Get-CimInstance Win32_Process -Filter "Name='py.exe'" | Where-Object { $_.CommandLine -match 'laya-service\\server\.py|mqtt_live_record\.py' } | ForEach-Object { Stop-Process -Id $_.ProcessId -Force; L "stopped py $($_.ProcessId)" }
Start-Sleep -Seconds 2

# 3. 环境变量
$envFile = Join-Path $root 'labguard-edge\src\main\resources\.env.local'
$apiKey = ''
if (Test-Path $envFile) {
    $line = (Get-Content $envFile -Encoding UTF8 | Where-Object { $_ -match '^\s*api_key\s*=' } | Select-Object -First 1)
    if ($line) { $apiKey = ($line -split '=', 2)[1].Trim().Trim('"') }
}
$env:LABGUARD_LLM_API_KEY = $apiKey
$env:LABGUARD_LLM_ENABLED = 'true'
$credFile = Join-Path $root 'teammate-kit\broker\credentials.txt'
$mqttUser = 'labguard'
$mqttPass = ''
if (Test-Path $credFile) {
    foreach ($line in Get-Content $credFile -Encoding UTF8) {
        if ($line -match '^\s*username\s*=\s*(.+)$') { $mqttUser = $Matches[1].Trim() }
        if ($line -match '^\s*password\s*=\s*(.+)$') { $mqttPass = $Matches[1].Trim() }
    }
}
$env:LABGUARD_MQTT_USERNAME = $mqttUser
$env:LABGUARD_MQTT_PASSWORD = $mqttPass
$env:LABGUARD_RDS_ENABLED = 'true'
$env:LABGUARD_RDS_PASSWORD = '123'
$env:LAYA_MODEL_DIR = Join-Path $root 'laya-service\models\labguard-laya'
$env:LAYA_DEVICE = 'cpu'
L "llm key: $(if ($apiKey) { 'loaded' } else { 'MISSING' })"

# 4. laya
$layaOut = Join-Path $env:TEMP 'laya-joint.out'
Remove-Item $layaOut -ErrorAction SilentlyContinue
Start-Process -FilePath py -ArgumentList '-3', (Join-Path $root 'laya-service\server.py') `
    -RedirectStandardOutput $layaOut -RedirectStandardError "$layaOut.err" -WindowStyle Hidden
L 'laya starting...'
for ($i = 0; $i -lt 60; $i++) {
    Start-Sleep -Seconds 2
    try {
        $h = Invoke-RestMethod 'http://127.0.0.1:8765/health' -TimeoutSec 2
        if ($h.status -eq 'ok') { L "laya ok: mode=$($h.mode)"; break }
    } catch { }
}
try { $h = Invoke-RestMethod 'http://127.0.0.1:8765/health' -TimeoutSec 2; L "laya health: $($h.mode)" } catch { L 'WARN: laya not healthy' }

# 5. edge
$edgeLog = Join-Path $env:TEMP 'edge-joint.log'
Remove-Item $edgeLog -ErrorAction SilentlyContinue
Start-Process -FilePath java -ArgumentList '-jar', 'target\labguard-edge-0.1.0.jar', '--server.port=8080', '--labguard.laya.enabled=true' `
    -WorkingDirectory (Join-Path $root 'labguard-edge') `
    -RedirectStandardOutput $edgeLog -RedirectStandardError "$edgeLog.err" -WindowStyle Hidden
L 'edge starting...'
Start-Sleep -Seconds 10
try { $h = Invoke-RestMethod 'http://127.0.0.1:8080/api/health' -TimeoutSec 5; L "edge ok: $($h.status)" } catch { L 'WARN: edge not healthy' }

# 6. 记录器
$recOut = Join-Path $env:TEMP 'recorder-joint.out'
Remove-Item $recOut -ErrorAction SilentlyContinue
Start-Process -FilePath py -ArgumentList '-3', (Join-Path $root 'teammate-kit\mqtt_live_record.py'), '--host', '192.168.100.101' `
    -WorkingDirectory (Join-Path $root 'teammate-kit') `
    -RedirectStandardOutput $recOut -RedirectStandardError "$recOut.err" -WindowStyle Hidden
L 'recorder started'

# 7. 监控窗口
$dataFile = Join-Path $root 'teammate-kit\data\mqtt-events-live.txt'
$cmd1 = "chcp 65001 > `$null; `$Host.UI.RawUI.WindowTitle = 'LabGuard - MQTT 实时'; Write-Host '硬件数据 / ACK / 状态' -ForegroundColor Green; Get-Content '$dataFile' -Encoding UTF8 -Tail 10 -Wait"
Start-Process powershell.exe -ArgumentList @('-NoExit', '-Command', $cmd1) -WindowStyle Normal
L 'windows opened'
L 'DONE'
Write-Host ''
Write-Host '完成。前端: http://127.0.0.1:8080/' -ForegroundColor Cyan
