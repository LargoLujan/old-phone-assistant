@echo off
call "C:\Program Files (x86)\Microsoft Visual Studio\2019\BuildTools\VC\Auxiliary\Build\vcvars64.bat" >nul
cd /d "%~dp0"
cl /nologo /EHsc /O2 /MT /W3 /utf-8 /std:c++17 /D_CRT_SECURE_NO_WARNINGS /DUNICODE /D_UNICODE puente.cpp /Fe:puente.exe /link /SUBSYSTEM:WINDOWS
