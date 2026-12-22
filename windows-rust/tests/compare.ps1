param([string]$ReferenceDir="$PSScriptRoot\..\..\windows",[switch]$Reverse)
$ErrorActionPreference='Stop'
Push-Location "$PSScriptRoot\.."
try {
    $csc=if($env:CSC_PATH){$env:CSC_PATH}else{(Get-Command csc.exe).Source}
    $target=if($env:CARGO_TARGET_DIR){$env:CARGO_TARGET_DIR}else{"$PWD\target"}
    $lab=Join-Path $target 'comparison'
    New-Item -ItemType Directory -Force $lab|Out-Null
    if(Get-NetTCPConnection -LocalPort 45673 -State Listen -ErrorAction SilentlyContinue){throw 'Test port 45673 occupied'}
    $link=Get-Content "$ReferenceDir\Link.cs" -Raw
    $desk=Get-Content "$ReferenceDir\Desktop.cs" -Raw
    if(!$link.Contains('Port = 43782;') -or !$desk.Contains('void StartServices()') -or !$desk.Contains('0x4003,0x56')){throw 'Expected v0.1.2 reference'}
    $link.Replace('Port = 43782;','Port = 45673;')|Set-Content "$lab\Link.cs" -Encoding utf8
    $desk.Replace('void StartServices()','internal void StartServices()').Replace('0x4003,0x56','0x4003,0x87')|Set-Content "$lab\Desktop.cs" -Encoding utf8
    & $csc /nologo /optimize+ /platform:x86 /codepage:65001 /main:ClipNear.Reference /r:System.Security.dll /r:System.Windows.Forms.dll /r:System.Drawing.dll "/out:$lab\Reference.exe" "$lab\Link.cs" "$lab\Desktop.cs" "$PSScriptRoot\Reference.cs"
    if($LASTEXITCODE){throw 'Reference build failed'}
    & $csc /nologo /optimize+ /platform:x64 /codepage:65001 "/out:$lab\Compare.exe" "$PSScriptRoot\Compare.cs"
    if($LASTEXITCODE){throw 'Driver build failed'}
    cargo build --locked --release --example loopback
    if($LASTEXITCODE){throw 'Loopback build failed'}
    $options=@()
    if($Reverse){$options+='reverse'}
    & "$lab\Compare.exe" "$lab\Reference.exe" "$target\release\examples\loopback.exe" @options
    if($LASTEXITCODE){throw 'Comparison failed'}
} finally {Pop-Location}
