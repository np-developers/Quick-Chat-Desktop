@echo off
mkdir out 2>nul
javac -d out QuickChatDesktop.java && copy /y gsf*.ttf out\ >nul && jar cfe QuickChatDesktop.jar QuickChatDesktop -C out .
pause
