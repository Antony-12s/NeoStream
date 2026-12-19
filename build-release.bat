@echo off
rem NeoStream one-click release build. Extra args are passed through, e.g.:
rem   build-release.bat            (rebuild current version)
rem   build-release.bat -BumpPatch (1.0.0 -> 1.0.1, then build)
setlocal
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0build-release.ps1" %*
set ERR=%ERRORLEVEL%
if not "%ERR%"=="0" echo. & echo BUILD-RELEASE FAILED (exit %ERR%)
if "%~1"=="" pause
exit /b %ERR%
