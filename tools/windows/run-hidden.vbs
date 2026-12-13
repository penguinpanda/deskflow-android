' Hidden launcher for the Deskflow input watchdog.
' Task Scheduler starts wscript.exe (a GUI-subsystem process), which starts
' pwsh.exe with SW_HIDE. No console window is ever shown, so nothing flashes.
Option Explicit
Dim fso, sh, base, exe, q, cmd
Set fso = CreateObject("Scripting.FileSystemObject")
Set sh = CreateObject("WScript.Shell")
base = fso.GetParentFolderName(WScript.ScriptFullName)
exe = sh.ExpandEnvironmentStrings("%ProgramFiles%") & "\PowerShell\7\pwsh.exe"
If Not fso.FileExists(exe) Then exe = "pwsh.exe"
q = Chr(34)
cmd = q & exe & q & " -NoProfile -NonInteractive -ExecutionPolicy Bypass -File " & q & base & "\ensure-input-pipeline.ps1" & q
sh.Run cmd, 0, True
