; Inno Setup script for the TremorTracker Windows installer (built by CI).
#define MyAppVersion GetEnv("QF_VERSION")
#if MyAppVersion == ""
  #define MyAppVersion "0.0.0"
#endif

[Setup]
AppId={{7C1B4D52-5E0B-4D6A-9B7F-3E2F5A1C9D41}
AppName=TremorTracker
AppVersion={#MyAppVersion}
AppVerName=TremorTracker {#MyAppVersion}
AppPublisher=LibexiL
AppPublisherURL=https://github.com/LibexiL/QuakeForge
DefaultDirName={localappdata}\Programs\QuakeForge
DisableProgramGroupPage=yes
PrivilegesRequired=lowest
OutputDir=..\dist-installer
OutputBaseFilename=QuakeForge-Setup-{#MyAppVersion}
SetupIconFile=..\assets\icon.ico
UninstallDisplayIcon={app}\QuakeForge.exe
Compression=lzma2/ultra64
SolidCompression=yes
WizardStyle=modern
CloseApplications=force
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible

[Tasks]
Name: "desktopicon"; Description: "Create a desktop shortcut"; Flags: unchecked
Name: "autostart"; Description: "Start TremorTracker automatically when I sign in (recommended for alerts)"

[Files]
Source: "..\dist\QuakeForge\*"; DestDir: "{app}"; Flags: recursesubdirs createallsubdirs ignoreversion

[InstallDelete]
; shortcuts from before the app was renamed
Type: files; Name: "{autoprograms}\QuakeForge.lnk"
Type: files; Name: "{autodesktop}\QuakeForge.lnk"
Type: filesandordirs; Name: "{app}\_internal"

[Icons]
Name: "{autoprograms}\TremorTracker"; Filename: "{app}\QuakeForge.exe"
Name: "{autodesktop}\TremorTracker"; Filename: "{app}\QuakeForge.exe"; Tasks: desktopicon

[Registry]
Root: HKCU; Subkey: "Software\Microsoft\Windows\CurrentVersion\Run"; ValueType: string; ValueName: "QuakeForge"; ValueData: """{app}\QuakeForge.exe"" --minimized"; Flags: uninsdeletevalue; Tasks: autostart

[Run]
; silent installs come from the in-app auto-updater: restart the app afterwards
Filename: "{app}\QuakeForge.exe"; Flags: nowait; Check: WizardSilent
Filename: "{app}\QuakeForge.exe"; Description: "Launch TremorTracker"; Flags: nowait postinstall skipifsilent

[UninstallRun]
Filename: "{cmd}"; Parameters: "/C taskkill /IM QuakeForge.exe /F"; Flags: runhidden; RunOnceId: "KillQF"
