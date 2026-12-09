@echo off
rem Odyssey relay agent uninstaller: kill agent + guard loop + ssh tunnel, then remove files
rem 1) Kill the java agent process (matched by relay-agent.jar, will not touch other java processes)
wmic path win32_process where "commandline like '%%relay-agent.jar%%' and name<>'wmic.exe'" call terminate >nul 2>&1
rem 2) Kill the start-relay.bat guard loop (a cmd window that restarts java every 10 seconds)
wmic path win32_process where "commandline like '%%start-relay.bat%%' and name<>'wmic.exe'" call terminate >nul 2>&1
rem 3) Kill legacy manual ssh tunnel (matched by .odyssey-tunnel key path, will not touch other ssh sessions)
wmic path win32_process where "commandline like '%%.odyssey-tunnel%%' and name<>'wmic.exe'" call terminate >nul 2>&1
rem 4) Remove startup entries (old and new) and the whole .odyssey-tunnel folder (includes SSH private key)
del "%APPDATA%\Microsoft\Windows\Start Menu\Programs\Startup\odyssey-relay.vbs" >nul 2>&1
del "%APPDATA%\Microsoft\Windows\Start Menu\Programs\Startup\odyssey-tunnel.vbs" >nul 2>&1
rd /s /q "%USERPROFILE%\.odyssey-tunnel" >nul 2>&1
echo Odyssey agent cleanup finished.
pause
