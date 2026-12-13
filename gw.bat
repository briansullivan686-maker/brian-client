@echo off
if not defined JAVA_HOME set "JAVA_HOME=%USERPROFILE%\.jdks\jdk-25.0.5+8"
call "%~dp0gradlew.bat" %*
