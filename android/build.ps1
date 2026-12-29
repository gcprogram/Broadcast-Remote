# Builds remote-bt-ir-mcp.apk without Gradle (aapt2 + javac + d8 + apksigner). Usage: powershell -File build.ps1
# Signed with the key shared by all apps of this workspace (../../Android_Signaturschluessel next to the project folder, not in Git).
# If it is missing the build stops: an APK with another key is not accepted as an update. -TemporaryKey: throwaway key, not for the phone.
param([string]$Keystore = "$PSScriptRoot\..\..\..\Android_Signaturschluessel\debug.keystore", [switch]$TemporaryKey)
$ErrorActionPreference = "Stop"
$shared = "$PSScriptRoot\..\..\..\android-sdk"
$sdk = if (Test-Path $shared) { $shared } elseif ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$bt = Get-ChildItem "$sdk\build-tools" -Directory -Filter "35.*" | Sort-Object Name | Select-Object -Last 1 -ExpandProperty FullName
if (-not $bt) { throw "Android build-tools 35 not found in $sdk" }
$jar = "$sdk\platforms\android-35\android.jar"
$here = $PSScriptRoot
$out = "$here\build"
Remove-Item $out -Recurse -Force -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force "$out\classes", "$out\dex" | Out-Null

& "$bt\aapt2.exe" compile --dir "$here\res" -o "$out\res.zip"
if ($LASTEXITCODE) { throw "aapt2 compile failed" }
& "$bt\aapt2.exe" link -o "$out\base.apk" -I $jar --manifest "$here\AndroidManifest.xml" --min-sdk-version 26 --target-sdk-version 34 -A "$here\assets" "$out\res.zip"
if ($LASTEXITCODE) { throw "aapt2 link failed" }

$src = Get-ChildItem "$here\src" -Recurse -Filter *.java | ForEach-Object FullName
& javac --release 8 -encoding UTF-8 -cp $jar -d "$out\classes" $src
if ($LASTEXITCODE) { throw "javac failed" }

& jar cf "$out\classes.jar" -C "$out\classes" .       # one file: the list of all classes can be too long for the command line
if ($LASTEXITCODE) { throw "jar failed" }
& "$bt\d8.bat" --lib $jar --min-api 26 --output "$out\dex" "$out\classes.jar"
if ($LASTEXITCODE) { throw "d8 failed" }

python -c "import zipfile,sys; z=zipfile.ZipFile(sys.argv[1],'a'); z.write(sys.argv[2],'classes.dex'); z.close()" "$out\base.apk" "$out\dex\classes.dex"
& "$bt\zipalign.exe" -f -p 4 "$out\base.apk" "$out\aligned.apk"
if ($LASTEXITCODE) { throw "zipalign failed" }

$ks = $Keystore
if ($TemporaryKey) {
    $ks = "$out\temporary.keystore"
    & keytool -genkeypair -keystore $ks -storepass android -keypass android -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Temporary debug"
} elseif (-not (Test-Path $ks)) { throw "Signing key not found: $ks (do not create a new one; -TemporaryKey for builds that do not go to the phone)" }
& "$bt\apksigner.bat" sign --ks $ks --ks-pass pass:android --key-pass pass:android --out "$here\remote-bt-ir-mcp.apk" "$out\aligned.apk"
if ($LASTEXITCODE) { throw "apksigner failed" }
"Done: $here\remote-bt-ir-mcp.apk"
