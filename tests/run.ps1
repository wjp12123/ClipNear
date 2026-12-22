param([string]$BuildDir="$PSScriptRoot\..\work\tests")
$ErrorActionPreference='Stop'
$csc=if($env:CSC_PATH){$env:CSC_PATH}else{(Get-Command csc.exe).Source}
New-Item -ItemType Directory -Force $BuildDir | Out-Null
& $csc /nologo /codepage:65001 /platform:x86 /optimize+ /r:System.Security.dll "/out:$BuildDir\LinkTests.exe" "$PSScriptRoot\..\windows\Link.cs" "$PSScriptRoot\LinkTests.cs"
if($LASTEXITCODE){throw "Test compile failed"}
& "$BuildDir\LinkTests.exe" "$BuildDir"
if($LASTEXITCODE){throw "Test run failed"}
