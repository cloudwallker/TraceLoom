@echo off
setlocal
cd /d "%~dp0"
set "RUNTIME=java.exe"
if exist "%ProgramFiles%\Java" for /d %%J in ("%ProgramFiles%\Java\jdk-*") do if exist "%%J\bin\java.exe" set "RUNTIME=%%J\bin\java.exe"
if defined JAVA_HOME if exist "%JAVA_HOME%\bin\java.exe" set "RUNTIME=%JAVA_HOME%\bin\java.exe"
if not exist "dist\TraceLoom.jar" (
  echo Build with build.ps1 first. JDK 17 or newer is required.
  pause
  exit /b 1
)
if "%~1"=="" (
  "%RUNTIME%" -Xmx2g -jar "dist\TraceLoom.jar" --open --count 500000 --seed 20260608
) else (
  "%RUNTIME%" -Xmx2g -jar "dist\TraceLoom.jar" --open %*
)
if errorlevel 1 pause
