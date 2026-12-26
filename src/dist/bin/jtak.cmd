@echo off
rem Starts JTAK Server with the bundled Java runtime, or the system one when there is none.
setlocal
set "HOME_DIR=%~dp0.."
set "JAVA=%HOME_DIR%\runtime\bin\java.exe"
if not exist "%JAVA%" (
  if defined JAVA_HOME (set "JAVA=%JAVA_HOME%\bin\java.exe") else (set "JAVA=java")
)
if not defined JTAK_JAVA_OPTS set "JTAK_JAVA_OPTS=-XX:MaxRAMPercentage=50"
set "JAR=%HOME_DIR%\lib\jtak-server.jar"
if /i "%~1"=="agent" set "JTAK_RELAUNCH=1"
set "COPY="
if /i "%~1"=="agent" set "COPY=jtak-agent.jar"
if /i "%~1"=="update" set "COPY=jtak-update.jar"
:start
rem Server control and an update by hand run from a copy of their own so that they can replace the server program.
if defined COPY (
  copy /y "%HOME_DIR%\lib\jtak-server.jar" "%HOME_DIR%\lib\%COPY%" >nul 2>&1 && set "JAR=%HOME_DIR%\lib\%COPY%"
)
"%JAVA%" %JTAK_JAVA_OPTS% -Djtak.home="%HOME_DIR%" -jar "%JAR%" %*
rem Server control exits with 75 after an update so that it starts again from the new program.
if /i "%~1"=="agent" if %ERRORLEVEL% equ 75 goto start
exit /b %ERRORLEVEL%
