@echo off
cd /d "%~dp0"
for /f "tokens=2 delims=:." %%c in ('chcp') do set "CP=%%c"
set "CP=%CP: =%"
set "STARFALL_CONSOLE_CODEPAGE=%CP%"
if exist "boot\font\StarfallMono.ttf" if not exist "%WINDIR%\Fonts\StarfallMono.ttf" copy /y "boot\font\StarfallMono.ttf" "%WINDIR%\Fonts\" >nul 2>&1
if exist "%WINDIR%\Fonts\StarfallMono.ttf" (
  reg add "HKCU\Console" /v FaceName /t REG_SZ /d "Starfall Mono" /f >nul 2>&1
) else (
  reg add "HKCU\Console" /v FaceName /t REG_SZ /d "Microsoft YaHei" /f >nul 2>&1
)
color 17
set STARFALL_BOOT_DEBUG=1
java -Xms128M -Xmx512M -jar server.jar nogui
