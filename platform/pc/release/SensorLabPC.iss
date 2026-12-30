#ifndef BuildVersion
  #error "BuildVersion is required"
#endif

[Setup]
AppId=SensorLabPC.Workbench
AppName=SensorLab PC
AppVersion={#BuildVersion}
AppPublisher=SensorLab
DefaultDirName={localappdata}\Programs\SensorLab PC
DefaultGroupName=SensorLab PC
PrivilegesRequired=lowest
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
MinVersion=10.0
OutputDir={#OutputFolder}
OutputBaseFilename=SensorLabPC-{#BuildVersion}-win-x64
Compression=lzma2
SolidCompression=yes
WizardStyle=modern
CloseApplications=yes
RestartApplications=no
UninstallDisplayIcon={app}\SensorLabPC.exe

[Files]
Source: "{#AppFolder}\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{autoprograms}\SensorLab PC"; Filename: "{app}\SensorLabPC.exe"

[Run]
Filename: "{app}\SensorLabPC.exe"; Description: "启动 SensorLab PC"; Flags: nowait postinstall skipifsilent
