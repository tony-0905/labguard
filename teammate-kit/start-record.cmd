@echo off
title LabGuard teammate MQTT recorder
chcp 65001 >nul
set "PYTHONIOENCODING=utf-8"
set "PATH=%~dp0broker\mosquitto;%PATH%"
call "%~dp0peer-config.cmd"
py -3 "%~dp0mqtt_record.py" --host "%LABGUARD_MQTT_HOST%" --port "%LABGUARD_MQTT_PORT%" --credentials-file "%~dp0broker\credentials.txt" %*
if errorlevel 1 echo MQTT recorder exited with an error.
pause
