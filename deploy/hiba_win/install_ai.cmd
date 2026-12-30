@echo off
rem HiBA AI installer: asks for administrator rights, then runs install_ai.ps1
powershell -NoProfile -Command "Start-Process powershell -Verb RunAs -ArgumentList '-NoProfile -NoExit -ExecutionPolicy Bypass -File \"%~dp0install_ai.ps1\" %*'"
