@echo off
rem MagViewer Desktop: the bundled Java runtime, every jar in lib\.
start "" "%~dp0runtime\bin\javaw.exe" -cp "%~dp0lib\*" com.magnity.desktop.MainKt %*
