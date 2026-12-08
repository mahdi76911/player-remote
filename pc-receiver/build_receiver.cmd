@echo off
rem Builds PlayerRemote.exe with the C# compiler that ships with Windows (.NET Framework 4).
rem The web pages in web\ are embedded into the exe.
cd /d "%~dp0"
"%WINDIR%\Microsoft.NET\Framework64\v4.0.30319\csc.exe" /nologo /optimize /target:winexe ^
  /out:PlayerRemote.exe /win32icon:receiver.ico /r:System.Windows.Forms.dll /r:System.Drawing.dll ^
  /resource:web\remote.html,remote.html /resource:web\connect.html,connect.html /resource:web\qrcode.js,qrcode.js ^
  Receiver.cs Net.cs
