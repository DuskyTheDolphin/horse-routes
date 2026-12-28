# Horse Routes (forgeward_routes) -- hand build (javac + jar, no Gradle).
# Rebuild:  powershell -ExecutionPolicy Bypass -File build.ps1
# Paths, as env vars: JDK (default JAVA_HOME), SERVER (a NeoForge 21.1.250 server dir with Create and Icy's Better Horses in mods\),
# CLIENTLIBS, CLIENTMODS (a mods folder with Shoulder Surfing Reloaded).
#
# Runs on both sides; compiles against the NAMED client jars, Create (the carrier), and, compile-only, Icy's Better Horses and
# Shoulder Surfing. clientlibs (git-ignored) = client-1.21.1-*-srg.jar + neoforge-21.1.250-client.jar, as a NeoForge 21.1.250
# installer run in client mode leaves them.
$ErrorActionPreference = "Stop"

if ($env:JDK) { $JDK = $env:JDK } elseif ($env:JAVA_HOME) { $JDK = $env:JAVA_HOME } else { $JDK = "C:\Program Files\Eclipse Adoptium\jdk-21.0.11.10-hotspot" }
if ($env:SERVER) { $SERVER = $env:SERVER } else { throw "set SERVER to a NeoForge 21.1.250 server dir" }
$PROJ = $PSScriptRoot
if ($env:CLIENTLIBS) { $CLIB = $env:CLIENTLIBS } else { $CLIB = Join-Path $PROJ "clientlibs" }
if ($env:CLIENTMODS) { $CMODS = $env:CLIENTMODS } else { $CMODS = Join-Path $SERVER "mods" }
$NFV  = "21.1.250"
$MCV  = "1.21.1-20240808.144430"
$LIB  = Join-Path $SERVER "libraries"
$NF   = Join-Path $LIB "net\neoforged\neoforge\$NFV"
$CLIENT_SRG = Join-Path $CLIB "client-$MCV-srg.jar"
$CLIENT_NF  = Join-Path $CLIB "neoforge-$NFV-client.jar"
if (-not ((Test-Path $CLIENT_SRG) -and (Test-Path $CLIENT_NF))) { throw "client jars missing in $CLIB" }

$BUILD  = Join-Path $PROJ "build"
$LIBS   = Join-Path $BUILD "libs"
$OUT    = Join-Path $BUILD "classes"
$JAROUT = Join-Path $PROJ "forgeward_routes-1.5.0.jar"
if (Test-Path $BUILD) { Remove-Item -Recurse -Force $BUILD }
New-Item -ItemType Directory -Force -Path $OUT, $LIBS | Out-Null

function Need($subdir, $pattern) {
    $hit = Get-ChildItem (Join-Path $LIB $subdir) -Recurse -Filter $pattern -ErrorAction SilentlyContinue |
           Sort-Object Name -Descending | Select-Object -First 1
    if (-not $hit) { throw "$pattern not found under $LIB\$subdir" }
    return $hit.FullName
}
function NeedJar($dir, $pattern) {
    $hit = Get-ChildItem $dir -Filter $pattern -ErrorAction SilentlyContinue | Sort-Object Name -Descending | Select-Object -First 1
    if (-not $hit) { throw "$pattern not found in $dir" }
    return $hit.FullName
}

$CREATE = NeedJar (Join-Path $SERVER "mods") "create-1.21.1-*.jar"
$ICY    = NeedJar (Join-Path $SERVER "mods") "icys-better-horses-*.jar"
$SSJAR  = NeedJar $CMODS "ShoulderSurfing-NeoForge-*.jar"
$MODJARS = @($CREATE, $ICY, $SSJAR)
Add-Type -AssemblyName System.IO.Compression.FileSystem
$cz = [System.IO.Compression.ZipFile]::OpenRead($CREATE)
try {
    foreach ($e in $cz.Entries) {
        if ($e.FullName -like "META-INF/jarjar/*.jar") {
            $dst = Join-Path $LIBS $e.Name
            [System.IO.Compression.ZipFileExtensions]::ExtractToFile($e, $dst, $true)
            $MODJARS += $dst
        }
    }
} finally { $cz.Dispose() }

$CP = @(
    $CLIENT_NF, $CLIENT_SRG,
    (Join-Path $NF "neoforge-$NFV-universal.jar"),
    (Need "net\neoforged\fancymodloader\loader" "loader-*.jar"),
    (Need "net\neoforged\bus" "bus-*.jar"),
    (Need "net\neoforged\mergetool" "mergetool-*-api.jar"),
    (Need "org\ow2\asm\asm-tree" "asm-tree-*.jar"), (Need "org\ow2\asm\asm" "asm-9*.jar"),
    (Need "com\mojang\logging" "logging-*.jar"),
    (Need "org\slf4j\slf4j-api" "slf4j-api-*.jar"),
    (Need "it\unimi\dsi\fastutil" "fastutil-*.jar"),
    (Need "com\mojang\datafixerupper" "datafixerupper-*.jar"),
    (Need "com\mojang\brigadier" "brigadier-*.jar"),
    (Need "com\mojang\authlib" "authlib-*.jar"),
    (Need "org\joml" "joml-*.jar"),
    (Need "com\google\code\gson\gson\2.10.1" "gson-*.jar"),
    (Need "io\netty\netty-buffer" "netty-buffer-*.jar"),
    (Need "io\netty\netty-common" "netty-common-*.jar"),
    (Need "io\netty\netty-transport" "netty-transport-4*.jar"),
    (Join-Path $LIB "net\fabricmc\sponge-mixin\0.15.2+mixin.0.8.7\sponge-mixin-0.15.2+mixin.0.8.7.jar")
) + $MODJARS
$CP = $CP -join ";"

Write-Host "[1/2] javac (Java 21) ..."
$SRC = @(Get-ChildItem -Recurse -Filter *.java (Join-Path $PROJ "src\main\java") | ForEach-Object { $_.FullName })
& (Join-Path $JDK "bin\javac.exe") -proc:none -encoding UTF-8 --release 21 -classpath $CP -d $OUT $SRC
if ($LASTEXITCODE -ne 0) { throw "javac failed ($LASTEXITCODE)" }

Write-Host "[2/2] jar ..."
$RES = Join-Path $PROJ "src\main\resources"
if (Test-Path $JAROUT) { Remove-Item -Force $JAROUT }
& (Join-Path $JDK "bin\jar.exe") --create --file $JAROUT -C $OUT . -C $RES .
if ($LASTEXITCODE -ne 0) { throw "jar failed ($LASTEXITCODE)" }
Write-Host "Built: $JAROUT"
