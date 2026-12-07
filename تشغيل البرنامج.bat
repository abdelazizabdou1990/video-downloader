@echo off
chcp 65001 >nul
title Video Downloader
cd /d "%~dp0"
set PYTHONUTF8=1

where python >nul 2>nul
if errorlevel 1 (
  echo Python is not installed. Download it from https://www.python.org/downloads/
  echo IMPORTANT: tick "Add python.exe to PATH" during installation.
  pause
  exit /b 1
)

echo Checking / updating components, please wait...
python -m pip install -q --disable-pip-version-check --upgrade -r requirements.txt

set OPEN_BROWSER=1
python app.py
pause
