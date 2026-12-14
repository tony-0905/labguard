@echo off
chcp 65001 >nul
cd /d "%~dp0.."
echo 正在启动 LabGuard 热点局域网训练包互传服务（端口 8899）...
echo 提示：如果 Windows 防火墙弹窗，请勾选“专用网络/公用网络”并点击“允许访问”。
echo.
py -3 laya-service\hotspot_share.py --port 8899
pause
