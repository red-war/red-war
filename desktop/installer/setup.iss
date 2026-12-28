; The installer of the program for Windows, made by Inno Setup 6. The task :desktop:packageInstaller tells the version and where the program is.

; MultiWar is called 红警多开 as well, and also has a 游戏窗口.exe. Both can be installed at the same time, so everything has to be different here.
#define Name "红警大战桌面版"
#define Executable "红警多开.exe"

[Setup]
; This has to stay as it is, so that each version takes the place of the one before
AppId={{8CD7FE9A-7624-4C5A-BB61-967026EC1227}
AppName={#Name}
AppVersion={#ProgramVersion}
AppPublisher=RedWar
DefaultDirName={autopf}\{#Name}
; The program only writes to a folder of the user, so nobody has to be an administrator
PrivilegesRequired=lowest
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
MinVersion=10.0
DisableProgramGroupPage=yes
; It can be open while a new version is installed. Its launcher has no window that could be asked to close. The games notice when the program
; is gone, and save their data then
CloseApplications=force
RestartApplications=no
OutputBaseFilename={#Name}v{#ProgramVersion}安装程序
SetupIconFile=..\..\native\windows\icon.ico
UninstallDisplayIcon={app}\{#Executable}
VersionInfoVersion={#GameVersion}
Compression=lzma2/ultra64
SolidCompression=yes
WizardStyle=modern

[Languages]
Name: "chs"; MessagesFile: "ChineseSimplified.isl"

[Tasks]
Name: "desktopicon"; Description: "{cm:CreateDesktopIcon}"; GroupDescription: "{cm:AdditionalIcons}"; Flags: unchecked

[Files]
Source: "{#ProgramFolder}\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{autoprograms}\{#Name}"; Filename: "{app}\{#Executable}"
Name: "{autodesktop}\{#Name}"; Filename: "{app}\{#Executable}"; Tasks: desktopicon

[Run]
Filename: "{app}\{#Executable}"; Description: "{cm:LaunchProgram,{#Name}}"; Flags: nowait postinstall skipifsilent
