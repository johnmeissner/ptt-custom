; Inno Setup script for Mesh PTT. Built by CI:  iscc /DAppVersion=1.0.21 packaging\installer.iss
; Silent install (Intune / GPO / SCCM):  MeshPTT-Setup-x.y.z.exe /VERYSILENT /ALLUSERS
#ifndef AppVersion
  #define AppVersion "0.0.0"
#endif

[Setup]
AppId={{B3D2A7E1-5C64-4F0B-9A8E-7D1C3E59F2A6}
AppName=Mesh PTT
AppVersion={#AppVersion}
AppVerName=Mesh PTT {#AppVersion}
AppPublisher=Radiomesh
AppPublisherURL=https://github.com/johnmeissner/ptt-custom
DefaultDirName={autopf}\Mesh PTT
DefaultGroupName=Mesh PTT
DisableProgramGroupPage=yes
OutputDir=..\out
OutputBaseFilename=MeshPTT-Setup-{#AppVersion}
SetupIconFile=..\build\app.ico
UninstallDisplayIcon={app}\Mesh PTT.exe
Compression=lzma2/max
SolidCompression=yes
WizardStyle=modern
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
; Per-user install without admin rights by default; admins / MDM can install for all users.
PrivilegesRequired=lowest
PrivilegesRequiredOverridesAllowed=dialog commandline
CloseApplications=yes
RestartApplications=no

[Tasks]
Name: "desktopicon"; Description: "Create a desktop shortcut"; GroupDescription: "Shortcuts:"
Name: "startup"; Description: "Start Mesh PTT when I sign in"; GroupDescription: "Startup:"; Flags: unchecked

[Files]
Source: "..\dist\Mesh PTT\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{autoprograms}\Mesh PTT"; Filename: "{app}\Mesh PTT.exe"
Name: "{autodesktop}\Mesh PTT"; Filename: "{app}\Mesh PTT.exe"; Tasks: desktopicon

[Registry]
Root: HKCU; Subkey: "Software\Microsoft\Windows\CurrentVersion\Run"; ValueType: string; \
  ValueName: "Mesh PTT"; ValueData: """{app}\Mesh PTT.exe"" --minimized"; \
  Flags: uninsdeletevalue; Tasks: startup

[Run]
; Let other radios on the LAN reach this one directly (UDP mesh links). Needs an all-users install;
; otherwise Windows asks the first time the app listens.
Filename: "{sys}\netsh.exe"; Parameters: "advfirewall firewall add rule name=""Mesh PTT"" dir=in action=allow program=""{app}\Mesh PTT.exe"" enable=yes"; \
  Flags: runhidden; Check: IsAdminInstallMode
Filename: "{app}\Mesh PTT.exe"; Description: "Start Mesh PTT"; Flags: nowait postinstall skipifsilent

[UninstallRun]
Filename: "{sys}\netsh.exe"; Parameters: "advfirewall firewall delete rule name=""Mesh PTT"""; Flags: runhidden; RunOnceId: "Firewall"; Check: IsAdminInstallMode
Filename: "{sys}\taskkill.exe"; Parameters: "/F /IM ""Mesh PTT.exe"""; Flags: runhidden; RunOnceId: "KillApp"
