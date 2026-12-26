@echo off
setlocal
chcp 65001 >nul
cd /d "%~dp0"
title PC IoT Remote v2 - build

where cargo >nul 2>nul
if errorlevel 1 (
  echo [ERROR] Rust가 설치되어 있지 않습니다. https://rustup.rs 에서 설치 후 다시 실행하세요.
  echo         이 저장소에 포함된 pc-iot-remote.exe 를 그대로 실행해도 됩니다.
  pause
  exit /b 1
)

echo [1/2] 릴리스 빌드 중 (cargo build --release --locked)...
cargo build --release --locked
if errorlevel 1 goto :fail

echo [2/2] 실행 파일 복사: pc-iot-remote.exe
copy /y "target\release\pc-iot-remote.exe" "pc-iot-remote.exe" >nul
if errorlevel 1 goto :fail

echo.
echo 완료: %~dp0pc-iot-remote.exe
echo 업데이트 확인: pc-iot-remote.exe --check-update [--update-repo owner/repo]
pause
exit /b 0

:fail
echo.
echo [ERROR] 빌드에 실패했습니다. 위 메시지를 확인하세요.
pause
exit /b 1
