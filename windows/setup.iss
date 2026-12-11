; Nova Connect installer (per user, no administrator needed)
[Setup]
AppId={{6F3B8C2E-9A51-4E0B-A4D7-2C1E5B7F9D31}
AppName=Nova Connect
AppVersion=1.0.{#Build}
AppPublisher=A.HAMROUNI
DefaultDirName={localappdata}\Programs\NovaConnect
DisableDirPage=yes
DisableProgramGroupPage=yes
PrivilegesRequired=lowest
CloseApplications=force
Compression=lzma2
SetupIconFile=icon.ico
UninstallDisplayIcon={app}\NovaConnect.exe
OutputDir=..\out
OutputBaseFilename=NovaConnect-1.0-build-{#Label}-setup

[Files]
Source: "bin\Release\net48\NovaConnect.exe*"; DestDir: "{app}"; Flags: ignoreversion

[Icons]
Name: "{autoprograms}\Nova Connect"; Filename: "{app}\NovaConnect.exe"
Name: "{autodesktop}\Nova Connect"; Filename: "{app}\NovaConnect.exe"

[Registry]
Root: HKCU; Subkey: "Software\Microsoft\Windows\CurrentVersion\Run"; ValueType: none; ValueName: "NovaConnect"; Flags: uninsdeletevalue

[Run]
Filename: "{app}\NovaConnect.exe"; Description: "Start Nova Connect"; Flags: nowait postinstall

[UninstallRun]
Filename: "{sys}\taskkill.exe"; Parameters: "/IM NovaConnect.exe /F"; Flags: runhidden; RunOnceId: "stop"
Filename: "{app}\NovaConnect.exe"; Parameters: "--restore-proxy"; Flags: runhidden waituntilterminated; RunOnceId: "proxy"
