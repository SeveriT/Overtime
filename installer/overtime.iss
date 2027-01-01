; Setup .exe for Overtime, made with Inno Setup 6 from the app image that createDistributable builds.
; Build it with: .\gradlew :composeApp:packageSetup  (passes AppVersion; the result is in installer\output)
;
; Installs for the current user only, so there's no admin prompt. Settings in %APPDATA%\Overtime are
; never touched, not even by uninstalling.

#ifndef AppVersion
  #error Build with gradlew :composeApp:packageSetup, which passes the version.
#endif
#define AppImage "..\composeApp\build\compose\binaries\main\app\Overtime"
#define VlcDownloadUrl "https://www.videolan.org/vlc/download-windows.html"

[Setup]
; Identifies Overtime to later versions of this setup: never change it.
AppId={{B7C52E0A-94D1-4F3B-8E66-1D0F5A7C2E93}
AppName=Overtime
AppVersion={#AppVersion}
AppVerName=Overtime {#AppVersion}
AppPublisher=Severi
AppPublisherURL=https://github.com/SeveriT/Overtime
VersionInfoVersion={#AppVersion}
PrivilegesRequired=lowest
; %LOCALAPPDATA%\Programs\Overtime
DefaultDirName={autopf}\Overtime
DisableProgramGroupPage=yes
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
MinVersion=10.0
OutputDir=output
OutputBaseFilename=Overtime-{#AppVersion}-windows-x64-setup
SetupIconFile=..\composeApp\icons\overtime.ico
UninstallDisplayIcon={app}\Overtime.exe
UninstallDisplayName=Overtime
WizardStyle=modern
Compression=lzma2/max
SolidCompression=yes
; A running Overtime is closed first (Setup asks, unless it's silent).
CloseApplications=force
RestartApplications=no
ChangesAssociations=yes

[Tasks]
Name: desktopicon; Description: "{cm:CreateDesktopIcon}"; GroupDescription: "{cm:AdditionalIcons}"

[InstallDelete]
; The jars have a hash in their names, so the previous version's would otherwise stay behind.
Type: filesandordirs; Name: "{app}\app"
Type: filesandordirs; Name: "{app}\runtime"

[Files]
Source: "{#AppImage}\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{autoprograms}\Overtime"; Filename: "{app}\Overtime.exe"; WorkingDir: "{app}"; Comment: "Overtime IPTV player"
Name: "{autodesktop}\Overtime"; Filename: "{app}\Overtime.exe"; WorkingDir: "{app}"; Comment: "Overtime IPTV player"; Tasks: desktopicon

[Registry]
; Lists Overtime under "Open with" for video files and in Settings > Default apps. Which app is the
; default stays the user's own choice, and other programs' entries for these types are left alone.
Root: HKCU; Subkey: "Software\Classes\Overtime.Video"; ValueType: string; ValueName: ""; ValueData: "Video file"; Flags: uninsdeletekey
Root: HKCU; Subkey: "Software\Classes\Overtime.Video\DefaultIcon"; ValueType: string; ValueName: ""; ValueData: "{app}\Overtime.exe,0"
Root: HKCU; Subkey: "Software\Classes\Overtime.Video\shell\open"; ValueType: string; ValueName: "FriendlyAppName"; ValueData: "Overtime"
Root: HKCU; Subkey: "Software\Classes\Overtime.Video\shell\open\command"; ValueType: string; ValueName: ""; ValueData: """{app}\Overtime.exe"" ""%1"""
Root: HKCU; Subkey: "Software\Classes\Applications\Overtime.exe"; ValueType: string; ValueName: "FriendlyAppName"; ValueData: "Overtime"; Flags: uninsdeletekey
Root: HKCU; Subkey: "Software\Classes\Applications\Overtime.exe\shell\open\command"; ValueType: string; ValueName: ""; ValueData: """{app}\Overtime.exe"" ""%1"""
Root: HKCU; Subkey: "Software\Overtime"; Flags: uninsdeletekey
Root: HKCU; Subkey: "Software\Overtime\Capabilities"; ValueType: string; ValueName: "ApplicationName"; ValueData: "Overtime"
Root: HKCU; Subkey: "Software\Overtime\Capabilities"; ValueType: string; ValueName: "ApplicationDescription"; ValueData: "IPTV and video player"
Root: HKCU; Subkey: "Software\Overtime\Capabilities"; ValueType: string; ValueName: "ApplicationIcon"; ValueData: "{app}\Overtime.exe,0"
Root: HKCU; Subkey: "Software\RegisteredApplications"; ValueType: string; ValueName: "Overtime"; ValueData: "Software\Overtime\Capabilities"; Flags: uninsdeletevalue

; The same types as VIDEO_EXTENSIONS in LocalLibrary.kt.
#dim VideoTypes[16] {"mkv", "mp4", "m4v", "avi", "mov", "wmv", "ts", "m2ts", "mts", "webm", "mpg", "mpeg", "flv", "ogv", "3gp", "divx"}
#define I
#sub RegisterVideoType
Root: HKCU; Subkey: "Software\Overtime\Capabilities\FileAssociations"; ValueType: string; ValueName: ".{#VideoTypes[I]}"; ValueData: "Overtime.Video"
Root: HKCU; Subkey: "Software\Classes\.{#VideoTypes[I]}\OpenWithProgids"; ValueType: string; ValueName: "Overtime.Video"; ValueData: ""; Flags: uninsdeletevalue
#endsub
#for {I = 0; I < DimOf(VideoTypes); I++} RegisterVideoType

[Run]
Filename: "{app}\Overtime.exe"; Description: "{cm:LaunchProgram,Overtime}"; Flags: nowait postinstall skipifsilent

[Code]
var
  VlcPage: TWizardPage;
  VlcStatus, VlcHelp: TNewStaticText;
  VlcDownload, VlcCheck: TNewButton;

{ VLC's version in this folder, e.g. 3.0.24.0; empty when there's no VLC in it. }
function VlcVersion(Folder: String): String;
begin
  if not GetVersionNumbersString(AddBackslash(Folder) + 'libvlc.dll', Result) then Result := '';
end;

{ Looks where Overtime does (see VlcInstall.kt): only VLC 3 in its 64-bit version will do. }
function FindVlc(var Status: String): Boolean;
var
  Folder, Version: String;
begin
  Version := '';
  if RegQueryStringValue(HKLM64, 'SOFTWARE\VideoLAN\VLC', 'InstallDir', Folder) then Version := VlcVersion(Folder);
  if Version = '' then begin
    Folder := ExpandConstant('{commonpf64}\VideoLAN\VLC');
    Version := VlcVersion(Folder);
  end;
  Result := Copy(Version, 1, 2) = '3.';
  if Result then
    Status := 'VLC ' + Version + ' was found in ' + Folder + '.'
  else if Version <> '' then
    Status := 'VLC ' + Version + ' is installed, but Overtime needs VLC 3.'
  else if RegQueryStringValue(HKLM32, 'SOFTWARE\VideoLAN\VLC', 'InstallDir', Folder) and (VlcVersion(Folder) <> '') then
    Status := 'The VLC on this PC is the 32-bit version, but Overtime needs the 64-bit one.'
  else
    Status := 'VLC was not found on this PC.';
end;

procedure UpdateVlcPage;
var
  Status: String;
  Found: Boolean;
begin
  Found := FindVlc(Status);
  VlcStatus.Caption := Status;
  if Found then
    VlcHelp.Caption := 'Nothing more to do here.'
  else
    VlcHelp.Caption := 'Download VLC 3 (64-bit) and install it, then press Check again. You can also carry on and install VLC later.';
  VlcDownload.Visible := not Found;
  VlcCheck.Visible := not Found;
end;

procedure VlcDownloadClick(Sender: TObject);
var
  ErrorCode: Integer;
begin
  ShellExec('open', '{#VlcDownloadUrl}', '', '', SW_SHOWNORMAL, ewNoWait, ErrorCode);
end;

procedure VlcCheckClick(Sender: TObject);
begin
  UpdateVlcPage;
end;

function PageText(Top, Height: Integer): TNewStaticText;
begin
  Result := TNewStaticText.Create(VlcPage);
  Result.Parent := VlcPage.Surface;
  Result.AutoSize := False;
  Result.WordWrap := True;
  Result.SetBounds(0, ScaleY(Top), VlcPage.SurfaceWidth, ScaleY(Height));
end;

function PageButton(Caption: String; Left: Integer): TNewButton;
begin
  Result := TNewButton.Create(VlcPage);
  Result.Parent := VlcPage.Surface;
  Result.Caption := Caption;
  Result.SetBounds(ScaleX(Left), ScaleY(96), ScaleX(120), WizardForm.NextButton.Height);
end;

procedure InitializeWizard;
begin
  VlcPage := CreateCustomPage(wpWelcome, 'VLC media player', 'Overtime plays video with the VLC installed on this PC.');
  VlcStatus := PageText(0, 36);
  VlcStatus.Font.Style := [fsBold];
  VlcHelp := PageText(42, 48);
  VlcDownload := PageButton('Download VLC', 0);
  VlcDownload.OnClick := @VlcDownloadClick;
  VlcCheck := PageButton('Check again', 128);
  VlcCheck.OnClick := @VlcCheckClick;
  UpdateVlcPage;
end;

procedure CurPageChanged(CurPageID: Integer);
begin
  if CurPageID = VlcPage.ID then UpdateVlcPage;
end;
