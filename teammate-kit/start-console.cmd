@echo off
title LabGuard teammate MQTT console
chcp 65001 >nul
set "PYTHONIOENCODING=utf-8"
set "PATH=%~dp0broker\mosquitto;%PATH%"
call "%~dp0peer-config.cmd"
py -3 "%~dp0pc_mqtt_console.py" --host "%LABGUARD_MQTT_HOST%" --port "%LABGUARD_MQTT_PORT%" --credentials-file "%~dp0broker\credentials.txt" %*
if errorlevel 1 echo MQTT console exited with an error.
pause
