param(
    [string]$BuildDir = "$PSScriptRoot\work\build",
    [string]$OutDir = $PSScriptRoot,
    [string]$BuildToolsDir,
    [string]$SigningDir = "$PSScriptRoot\work\signing",
    [ValidateSet('all','android','windows')][string]$Target='all'
)
$ErrorActionPreference='Stop'
function Run-Tool([string]$Tool,[string[]]$Arguments) {
    & $Tool @Arguments
    if($LASTEXITCODE -ne 0){throw "Build failed in $(Split-Path $Tool -Leaf)"}
}
$BuildDir=[IO.Path]::GetFullPath($BuildDir)
New-Item -ItemType Directory -Force $BuildDir,$OutDir | Out-Null
if($Target -ne 'android') {
    $csc=if($env:CSC_PATH){$env:CSC_PATH}else{(Get-Command csc.exe).Source}
    Run-Tool $csc @('/nologo','/target:winexe','/platform:x86','/optimize+','/utf8output','/codepage:65001','/r:System.Security.dll','/r:System.Drawing.dll','/r:System.Windows.Forms.dll',
        "/out:$OutDir\ClipNear-CSharp.exe","/win32icon:$PSScriptRoot\windows\app.ico","$PSScriptRoot\windows\Link.cs","$PSScriptRoot\windows\Desktop.cs")
}
if($Target -eq 'windows'){return}
if(!$BuildToolsDir){$BuildToolsDir="$env:ANDROID_HOME\build-tools\36.1.0"}
$platform="$env:ANDROID_HOME\platforms\android-36\android.jar"
$java="$env:JAVA_HOME\bin\java.exe"
$jar=if($env:JAR_EXE){$env:JAR_EXE}else{"$env:JAVA_HOME\bin\jar.exe"}
$stdlib="$env:KOTLIN_HOME\lib\kotlin-stdlib.jar"
$zxing="$BuildDir\zxing-core-3.5.3.jar"
if(!(Test-Path $zxing)){
    Invoke-WebRequest 'https://repo.maven.apache.org/maven2/com/google/zxing/core/3.5.3/core-3.5.3.jar' -OutFile $zxing
}
if((Get-FileHash $zxing).Hash -ne '8D8064C1636FDAEF7189DD9055C7D59950A8940A12F2293956446EC3C109FD82'){
    throw 'ZXing checksum mismatch'
}
$src="$PSScriptRoot\android"
$job=Join-Path $BuildDir ([Guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Force "$job\generated","$job\classes","$job\dex" | Out-Null
Run-Tool "$BuildToolsDir\aapt2.exe" @('compile','--dir',"$src\res",'-o',"$job\res.zip")
Run-Tool "$BuildToolsDir\aapt2.exe" @('link','-I',$platform,'--manifest',"$src\AndroidManifest.xml",'--java',"$job\generated",'-o',"$job\app.apk","$job\res.zip")
Run-Tool "$env:JAVA_HOME\bin\javac.exe" @('-Xlint:-options','--release','8','-d',"$job\classes","$job\generated\app\clipnear\R.java")
$sources=(Get-ChildItem "$src\src\*.kt").FullName
Run-Tool $java (@('-Xmx1200m','-cp',"$env:KOTLIN_HOME\lib\*",'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler','-no-reflect','-no-stdlib','-jvm-target','1.8','-classpath',"$platform;$stdlib;$zxing;$job\classes",'-d',"$job\classes")+$sources)
Run-Tool $jar @('cf',"$job\compiled.jar",'-C',"$job\classes",'.')
Run-Tool $java @('-Xmx1500m','-cp',"$BuildToolsDir\lib\d8.jar",'com.android.tools.r8.D8','--release','--min-api','29','--lib',$platform,'--output',"$job\dex","$job\compiled.jar",$stdlib,$zxing)
Run-Tool $jar @('uf',"$job\app.apk",'-C',"$job\dex",'classes.dex','-C',$PSScriptRoot,'QR-LICENSES.txt')
Run-Tool "$BuildToolsDir\zipalign.exe" @('-f','4',"$job\app.apk","$job\aligned.apk")
New-Item -ItemType Directory -Force $SigningDir | Out-Null
$pass="$SigningDir\protected.txt"
$ks="$SigningDir\local.p12"
if(!(Test-Path $pass)){
    $random=[byte[]]::new(32)
    [Security.Cryptography.RandomNumberGenerator]::Fill($random)
    ConvertTo-SecureString ([Convert]::ToBase64String($random)) -AsPlainText -Force | ConvertFrom-SecureString | Set-Content -LiteralPath $pass
}
try {
    $env:CLIPNEAR_LOCAL_PASS=Get-Content -LiteralPath $pass | ConvertTo-SecureString | ConvertFrom-SecureString -AsPlainText
    if(!(Test-Path $ks)){
        Run-Tool "$env:JAVA_HOME\bin\keytool.exe" @('-genkeypair','-alias','clipnear','-keyalg','RSA','-keysize','3072','-validity','9000','-dname','CN=ClipNear Local Development','-keystore',$ks,'-storetype','PKCS12','-storepass:env','CLIPNEAR_LOCAL_PASS')
    }
    $signer="$BuildToolsDir\lib\apksigner.jar"
    Run-Tool $java @('-jar',$signer,'sign','--ks',$ks,'--ks-pass','env:CLIPNEAR_LOCAL_PASS','--v4-signing-enabled','false','--out',"$OutDir\ClipNear.apk","$job\aligned.apk")
    Run-Tool $java @('-jar',$signer,'verify',"$OutDir\ClipNear.apk")
} finally {
    Remove-Item Env:\CLIPNEAR_LOCAL_PASS -ErrorAction SilentlyContinue
}
