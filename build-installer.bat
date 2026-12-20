@echo off
setlocal enableextensions
REM ============================================================
REM  QuickChat Desktop - Windows installer (MSI) builder
REM  Needs on THIS PC only: JDK 21 (jpackage + jlink) and WiX 3.x
REM  The installer carries its own Java runtime, so the target PC
REM  does NOT need Java.
REM ============================================================
cd /d "%~dp0"

set APP_NAME=QuickChat
set APP_VERSION=10.7.0
set MAIN_JAR=QuickChatDesktop.jar

if not exist "%MAIN_JAR%" (
  echo [ERROR] %MAIN_JAR% not found in %CD%
  pause & exit /b 1
)

where jpackage >nul 2>nul || (
  echo [ERROR] jpackage not found. Add JDK 21 \bin to PATH or set JAVA_HOME.
  pause & exit /b 1
)
where candle >nul 2>nul || (
  echo [ERROR] WiX 3.x not found in PATH ^(candle.exe / light.exe^).
  echo         Add e.g. "C:\Program Files ^(x86^)\WiX Toolset v3.14\bin" to PATH.
  pause & exit /b 1
)

echo.
echo [1/4] Cleaning old build...
if exist build rmdir /s /q build
if exist dist rmdir /s /q dist
mkdir build\input
mkdir dist

echo [2/4] Preparing input folder...
copy /y "%MAIN_JAR%" build\input\ >nul
REM optional: ffmpeg.exe next to the jar = video preview/playback works after install
if exist ffmpeg.exe (
  copy /y ffmpeg.exe build\input\ >nul
  echo       ffmpeg.exe bundled
) else (
  echo       ffmpeg.exe not found - video playback will fall back to system player
)

echo [3/4] Creating small private Java runtime ^(jlink^)...
jlink --add-modules java.desktop,java.logging,java.prefs,java.naming,java.management,jdk.unsupported ^
      --strip-debug --no-header-files --no-man-pages --compress=2 --output build\runtime
if errorlevel 1 ( echo [ERROR] jlink failed & pause & exit /b 1 )

echo [4/4] Building installer ^(jpackage^)...
jpackage ^
  --type msi ^
  --name "%APP_NAME%" ^
  --app-version %APP_VERSION% ^
  --vendor "QuickChat" ^
  --description "QuickChat Desktop - chat and file sharing with your phone" ^
  --input build\input ^
  --main-jar %MAIN_JAR% ^
  --main-class QuickChatDesktop ^
  --runtime-image build\runtime ^
  --icon icon.ico ^
  --dest dist ^
  --win-menu ^
  --win-menu-group "QuickChat" ^
  --win-shortcut ^
  --win-shortcut-prompt ^
  --win-dir-chooser ^
  --win-upgrade-uuid 6b1d5c2e-3f64-4c0b-9a57-2f0f7a1c9e42
if errorlevel 1 ( echo [ERROR] jpackage failed & pause & exit /b 1 )

echo.
echo DONE. Installer: %CD%\dist\%APP_NAME%-%APP_VERSION%.msi
pause
