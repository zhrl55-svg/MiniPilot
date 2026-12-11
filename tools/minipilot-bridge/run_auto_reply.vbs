Set shell = CreateObject("WScript.Shell")
Set fso = CreateObject("Scripting.FileSystemObject")
dir = fso.GetParentFolderName(WScript.ScriptFullName)
py = "C:\Users\zhrl5\miniconda3\pythonw.exe"

Do
  shell.CurrentDirectory = dir
  shell.Run """" & py & """ """ & dir & "\hub_reply_watch.py"" --interval 2", 0, True
  WScript.Sleep 5000
Loop
