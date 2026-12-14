@echo off
chcp 65001 >nul
title LabGuard 一键联调
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0scripts\start-joint.ps1"
pause
