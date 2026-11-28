@echo off
setlocal EnableExtensions EnableDelayedExpansion
title Hebron Install - sign edited APK
chcp 65001 >nul

rem ============================================================
rem  Signs and aligns an APK whose manifest was edited by the
rem  "Hebron Install" app (its hidden APK editor). An edited APK
rem  has no valid signature, so Android refuses to install it
rem  until it is run through the official zipalign + apksigner
rem  tools. This script downloads them if needed, signs the file,
rem  and (if a phone is connected via adb) offers to install it.
rem
rem    Usage:  drag the edited .apk onto this file
rem        or: sign-edited-apk.bat "C:\path\to\no-icon.apk"
rem
rem  Needs: a Java runtime (JRE/JDK) already installed, so that
rem  Android's own sdkmanager / apksigner can run. If "java" is
rem  not recognised, install one first (e.g. https://adoptium.net)
rem  and run this script again.
rem ============================================================

set "IN=%~1"
if "%IN%"=="" (
    echo Usage: drag the edited .apk file onto this script, or run:
    echo   sign-edited-apk.bat "C:\path\to\no-icon.apk"
    goto end
)
if not exist "%IN%" (
    echo *** File not found: %IN%
    goto end
)

where java >nul 2>nul
if errorlevel 1 (
    echo *** Java was not found in PATH. apksigner needs a Java runtime to run.
    echo     Install one ^(e.g. https://adoptium.net^) and run this script again.
    goto end
)

set "SDKDIR=%LOCALAPPDATA%\hebron-android-sdk"
set "CMDTOOLS=%SDKDIR%\cmdline-tools\latest\bin"
set "BTDIR="
for /d %%D in ("%SDKDIR%\build-tools\*") do set "BTDIR=%%D"
if defined BTDIR if exist "%BTDIR%\apksigner.bat" goto have_tools

echo Build tools not found locally - downloading Android command-line tools...
echo (this happens once; it is cached in %SDKDIR%)
if not exist "%SDKDIR%" mkdir "%SDKDIR%"
powershell -NoProfile -ExecutionPolicy Bypass -Command "[Net.ServicePointManager]::SecurityProtocol=[Net.SecurityProtocolType]::Tls12; $ProgressPreference='SilentlyContinue'; Invoke-WebRequest 'https://dl.google.com/android/repository/commandlinetools-win-11076708_latest.zip' -OutFile '%TEMP%\hebron-cmdtools.zip'; Expand-Archive -Force '%TEMP%\hebron-cmdtools.zip' '%TEMP%\hebron-cmdtools'"
if not exist "%SDKDIR%\cmdline-tools" mkdir "%SDKDIR%\cmdline-tools"
move "%TEMP%\hebron-cmdtools\cmdline-tools" "%SDKDIR%\cmdline-tools\latest" >nul

echo Installing build-tools (accepting licenses)...
(for /l %%i in (1,1,20) do echo y) | "%CMDTOOLS%\sdkmanager.bat" --sdk_root="%SDKDIR%" --licenses >nul 2>nul
"%CMDTOOLS%\sdkmanager.bat" --sdk_root="%SDKDIR%" "build-tools;34.0.0" >nul 2>nul

for /d %%D in ("%SDKDIR%\build-tools\*") do set "BTDIR=%%D"
if not defined BTDIR goto no_tools
if not exist "%BTDIR%\apksigner.bat" goto no_tools

:have_tools
echo Using build-tools: %BTDIR%

rem ---------- debug signing key (generated once, reused after) ----------
set "KS=%SDKDIR%\hebron-debug.keystore"
if exist "%KS%" goto have_key
where keytool >nul 2>nul
if errorlevel 1 (
    echo *** keytool was not found ^(it ships with the JDK, not just the JRE^).
    echo     Install a JDK ^(e.g. https://adoptium.net, "JDK" not "JRE"^) and run again.
    goto end
)
echo Generating a signing key (first run only)...
keytool -genkeypair -v -keystore "%KS%" -alias hebron -keyalg RSA -keysize 2048 -validity 36500 -storepass hebron123 -keypass hebron123 -dname "CN=Hebron Install, O=Hebron, C=IL" >nul
:have_key

rem ---------- align + sign ----------
set "ALIGNED=%~dpn1-aligned.apk"
set "SIGNED=%~dpn1-signed.apk"
if exist "%ALIGNED%" del /q "%ALIGNED%"
if exist "%SIGNED%" del /q "%SIGNED%"

echo.
echo [1/2] Aligning...
"%BTDIR%\zipalign.exe" -f -p 4 "%IN%" "%ALIGNED%"
if errorlevel 1 (
    echo *** zipalign failed.
    goto end
)

echo [2/2] Signing...
call "%BTDIR%\apksigner.bat" sign --ks "%KS%" --ks-pass pass:hebron123 --key-pass pass:hebron123 --out "%SIGNED%" "%ALIGNED%"
if errorlevel 1 (
    echo *** apksigner failed.
    goto end
)

echo.
echo Done: %SIGNED%
echo (Signed with a locally generated key - it will not match the original app's
echo  signature, so install it fresh; it cannot update an existing install of
echo  the same app signed with a different key.)

rem ---------- optional: install straight away if a phone is connected ----------
set "ADB="
where adb >nul 2>nul
if not errorlevel 1 set "ADB=adb"
if not defined ADB if exist "%LOCALAPPDATA%\hebron-adb\platform-tools\adb.exe" set "ADB=%LOCALAPPDATA%\hebron-adb\platform-tools\adb.exe"
if not defined ADB goto end

"%ADB%" get-state >nul 2>nul
if errorlevel 1 goto end

echo.
set /p INSTALLNOW="A phone is connected. Install the signed APK now? (y/n): "
if /i "%INSTALLNOW%"=="y" "%ADB%" install -r "%SIGNED%"
goto end

:no_tools
echo.
echo *** Could not set up build-tools automatically. You can instead install
echo     Android Studio or the SDK command-line tools yourself and re-run this
echo     script, or sign the APK manually with zipalign + apksigner.
goto end

:end
echo.
pause
endlocal
