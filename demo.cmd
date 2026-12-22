@echo off
setlocal
cd /d "%~dp0"
if exist "%JAVA_HOME%\bin\java.exe" set "PATH=%JAVA_HOME%\bin;%PATH%"
if not exist "hospital-demo.jar" if exist "backend\pom.xml" (
    call start.cmd build
    exit /b
)
if not exist "hospital-demo.jar" (
    echo Please extract the entire ZIP before starting the demo.
    pause
    exit /b 1
)
echo Starting Smart Hospital. Keep this window open.
echo Once ready, the browser will open http://127.0.0.1:8080/
java -Djava.awt.headless=false -Dhospital.openBrowser=true -jar hospital-demo.jar
if errorlevel 1 (
    echo Check Java 21 and port 8080. If the demo is already running, open http://127.0.0.1:8080/
    pause
    exit /b 1
)
