@echo off
rem HiBA installer: asks for administrator rights, then runs install_hiba.ps1
powershell -NoProfile -Command "Start-Process powershell -Verb RunAs -ArgumentList '-NoProfile -NoExit -ExecutionPolicy Bypass -File \"%~dp0install_hiba.ps1\" %*'"
