@echo off
rem Choose what the HiBA AI may read: asks for administrator rights, then opens the menu
powershell -NoProfile -Command "Start-Process powershell -Verb RunAs -ArgumentList '-NoProfile -ExecutionPolicy Bypass -File \"%~dp0ai_access.ps1\"'"
