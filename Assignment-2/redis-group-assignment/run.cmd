@echo off
cd /d "%~dp0"
if not exist out mkdir out
if "%1"=="check" (
  if exist checks\Check.java (
    javac -encoding UTF-8 -d out src\*.java checks\Check.java
    if errorlevel 1 exit /b 1
    java -cp out Check %2
  ) else (
    javac -encoding UTF-8 -d out src\*.java checks\SmokeCheck.java
    if errorlevel 1 exit /b 1
    java -cp out SmokeCheck %2
  )
) else if "%1"=="worker" (
  javac -encoding UTF-8 -d out src\*.java
  if errorlevel 1 exit /b 1
  java -cp out KitchenWorker %2 %3
) else (
  javac -encoding UTF-8 -d out src\*.java
  if errorlevel 1 exit /b 1
  java -cp out App
)
