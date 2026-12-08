@echo off
chcp 65001 >nul
setlocal
cd /d "%~dp0"

echo.
echo ============================================
echo   LanCast  ---  build APK and prepare USB
echo ============================================
echo.

powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0tools\oneclick.ps1" -Ip 192.168.31.117

if errorlevel 1 (
  echo.
  echo BUILD FAILED - see the messages above.
  pause
  exit /b 1
)

echo.
echo Finished. The dist\USB-* folder is ready for a FAT32 USB stick.
pause
