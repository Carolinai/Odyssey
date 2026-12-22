@echo off
setlocal
rem One-click export of all Q&A snapshots (t_ask_record) to CSV + Markdown.
rem Stop the service first: the H2 file database can only be opened by one process.
rem All Chinese messages live in export-qna.ps1 (this file must stay pure ASCII).
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0export-qna.ps1" %*
