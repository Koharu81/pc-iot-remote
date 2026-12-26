@echo off
setlocal
chcp 65001 >nul
cd /d "%~dp0"
title PC IoT Remote

if not exist "pc-iot-remote.exe" (
  if exist "target\release\pc-iot-remote.exe" (
    copy /y "target\release\pc-iot-remote.exe" "pc-iot-remote.exe" >nul
  )
)

if not exist "pc-iot-remote.exe" (
  where cargo >nul 2>nul
  if errorlevel 1 (
    echo [ERROR] pc-iot-remote.exe 가 없고 Rust(cargo)도 설치되어 있지 않습니다.
    echo         https://rustup.rs 에서 Rust를 설치하거나 build-windows.bat 를 실행하세요.
    pause
    exit /b 1
  )
  echo [빌드] pc-iot-remote.exe 가 없어 cargo build --release 를 실행합니다...
  cargo build --release --locked
  if errorlevel 1 goto :fail
  copy /y "target\release\pc-iot-remote.exe" "pc-iot-remote.exe" >nul
)

pc-iot-remote.exe %*
echo.
pause
exit /b 0

:fail
echo [ERROR] 빌드에 실패했습니다. 위 메시지를 확인하세요.
pause
exit /b 1
