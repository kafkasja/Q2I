@echo off
rem Double-click to set up Q2I on a Meta Quest 2 (Windows).
rem Runs q2i-setup.ps1 from this folder; any arguments are passed on (for example -DryRun).
setlocal
title Q2I setup
set "RC=1"
set "SCRIPT=%~dp0q2i-setup.ps1"
if not exist "%SCRIPT%" set "SCRIPT=%~dp0tools\q2i-setup.ps1"
if not exist "%SCRIPT%" (
    echo Could not find q2i-setup.ps1 next to this file.
    echo.
    echo If you opened the Q2I zip file without extracting it: close this window,
    echo right-click the zip file, choose "Extract All...", open the extracted folder,
    echo then the "tools" folder, and double-click Q2I-Setup again.
    goto end
)
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%SCRIPT%" -Guided %*
set "RC=%ERRORLEVEL%"
:end
echo.
echo Press any key to close this window.
pause >nul
exit /b %RC%
