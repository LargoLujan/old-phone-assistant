@echo off
call "C:\Program Files (x86)\Microsoft Visual Studio\2019\BuildTools\VC\Auxiliary\Build\vcvars64.bat" >nul
cd /d "%~dp0"
cl /nologo /EHsc /O2 /MT /W3 /utf-8 prueba_fuente.cpp /Fe:prueba_fuente.exe
cl /nologo /EHsc /O2 /MT /W3 /utf-8 leer_camara.cpp /Fe:leer_camara.exe
