@echo off
setlocal
set RULE_TCP=ScanLink (LAN inbound)
set RULE_UDP=ScanLink (LAN discovery)
set PORT=49217

net session >nul 2>&1
if %errorlevel% neq 0 (
  powershell -NoProfile -Command "Start-Process -FilePath '%~f0' -Verb RunAs"
  exit /b
)

netsh advfirewall firewall delete rule name="%RULE_TCP" >nul 2>&1
netsh advfirewall firewall delete rule name="%RULE_UDP" >nul 2>&1
netsh advfirewall firewall add rule name="%RULE_TCP" dir=in action=allow protocol=TCP localport=%PORT% remoteip=localsubnet
netsh advfirewall firewall add rule name="%RULE_UDP" dir=in action=allow protocol=UDP localport=%PORT% remoteip=localsubnet

echo.
echo ScanLink inbound rules added for TCP/UDP %PORT%, scoped to the local subnet only.
echo.
pause
