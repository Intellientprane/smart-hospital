@echo off
setlocal
cd /d "%~dp0backend"
if /i "%~1"=="build" goto build
if exist target\hospital-demo.jar goto run
:build
    call mvnw.cmd -B -ntp package
    if errorlevel 1 goto failed
:run
echo Open http://127.0.0.1:8080/ in your browser after startup.
if exist "%JAVA_HOME%\bin\java.exe" set "PATH=%JAVA_HOME%\bin;%PATH%"
java -Djava.awt.headless=false -Dhospital.openBrowser=true -jar target\hospital-demo.jar
if errorlevel 1 goto failed
exit /b 0
:failed
echo Check Java 21, the build output and port 8080.
pause
exit /b 1
