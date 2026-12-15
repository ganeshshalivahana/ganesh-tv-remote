# Build Ganesh TV Remote (pure Java, no Gradle dependencies).
# Uses Android SDK aapt2 (build-tools 34) + d8 (build-tools 36;
# 34's d8 crashes under JDK 21 on some codebases) + javac (release 11).
# Signing: local tvremote.keystore (alias tvremote). Override the password
# with $env:TVREMOTE_KEYSTORE_PASS. BACK UP the keystore + password.
$ErrorActionPreference = "Stop"
Set-Location $PSScriptRoot

if (-not $env:JAVA_HOME) {
    $jdkCandidates = @(
        "C:\Program Files\Java\jdk-17",
        "C:\Program Files\Java\jdk-21",
        "C:\Program Files\Eclipse Adoptium\jdk-17*",
        "C:\Program Files\Eclipse Adoptium\jdk-21*",
        "C:\Program Files\Microsoft\jdk-17*"
    )
    foreach ($cand in $jdkCandidates) {
        $found = Get-Item $cand -ErrorAction SilentlyContinue | Select-Object -First 1
        if ($found -and (Test-Path "$($found.FullName)\bin\javac.exe")) {
            $env:JAVA_HOME = $found.FullName
            break
        }
    }
}
if ($env:JAVA_HOME) {
    $env:PATH = "$env:JAVA_HOME\bin;$env:PATH"
}

$SDK = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } elseif ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT } else { "$env:LOCALAPPDATA\Android\Sdk" }
$BT = "$SDK\build-tools\34.0.0"
$BT36 = "$SDK\build-tools\36.0.0"
$JAR = "$SDK\platforms\android-34\android.jar"
if (-not (Test-Path "$BT36\d8.bat")) { throw "build-tools 36.0.0 d8 not found at $BT36" }

if (Test-Path "build") { Get-ChildItem -Path "build" | Remove-Item -Recurse -Force }
New-Item -ItemType Directory -Force -Path "build\gen", "build\classes", "build\dex" | Out-Null

& "$BT\aapt2.exe" compile --dir res -o build\res.zip
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile failed" }

# assets/evinjectd: resident evdev injector daemon pushed to the TV at
# runtime (source native\evinject.c, armeabi-v7a). Rebuild with the NDK:
#   clang --target=armv7a-linux-androideabi29 -Os -s -o assets\evinjectd native\evinject.c
$assetArgs = @()
if (Test-Path "assets\evinjectd") { $assetArgs = @("-A", "assets") }

& "$BT\aapt2.exe" link -o build\linked.apk -I "$JAR" --manifest AndroidManifest.xml `
    --java build\gen --min-sdk-version 21 --target-sdk-version 34 `
    --version-code 15 --version-name "2.6.0" @assetArgs build\res.zip
if ($LASTEXITCODE -ne 0) { throw "aapt2 link failed" }

$javaFiles = Get-ChildItem -Recurse -Path src, build\gen -Filter "*.java" | Select-Object -ExpandProperty FullName
$javaFiles | Out-File -Encoding ascii build\sources.txt
& javac -encoding UTF-8 --release 11 -classpath "$JAR" -d build\classes "@build\sources.txt"
if ($LASTEXITCODE -ne 0) { throw "javac failed" }

& jar cf build\classes.jar -C build\classes .
if ($LASTEXITCODE -ne 0) { throw "jar failed" }

& "$BT36\d8.bat" --release --min-api 21 --lib "$JAR" --output build\dex build\classes.jar
if ($LASTEXITCODE -ne 0) { throw "d8 failed" }

Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem
$archive = [System.IO.Compression.ZipFile]::Open((Resolve-Path "build\linked.apk").Path, [System.IO.Compression.ZipArchiveMode]::Update)
try {
    [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($archive, (Resolve-Path "build\dex\classes.dex").Path, "classes.dex", [System.IO.Compression.CompressionLevel]::Optimal) | Out-Null
} finally {
    $archive.Dispose()
}

& "$BT\zipalign.exe" -f 4 build\linked.apk build\aligned.apk
if ($LASTEXITCODE -ne 0) { throw "zipalign failed" }

$KS = "tvremote.keystore"
$KSPASS = if ($env:TVREMOTE_KEYSTORE_PASS) { $env:TVREMOTE_KEYSTORE_PASS } else { "tvremote" }
if (-not (Test-Path $KS)) {
    & keytool -genkeypair -keystore $KS -storepass $KSPASS -keypass $KSPASS -alias tvremote `
        -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Ganesh TV Remote" | Out-Null
}

& "$BT\apksigner.bat" sign --ks $KS --ks-pass pass:$KSPASS --key-pass pass:$KSPASS `
    --out build\ganesh-tv-remote.apk build\aligned.apk
if ($LASTEXITCODE -ne 0) { throw "apksigner failed" }

Write-Host "Built build\ganesh-tv-remote.apk"
