<#
.SYNOPSIS
  飞书防撤回 Xposed 模块构建脚本（可移植版）

.DESCRIPTION
  自动探测 NDK / Android SDK / JDK / Keystore，无需硬编码绝对路径。
  clone 后只需系统装有这些工具即可一键构建。

.PARAMETER NdkPath
  手动指定 Android NDK 根目录（覆盖自动探测）

.PARAMETER SdkRoot
  手动指定 Android SDK 根目录（覆盖自动探测）

.PARAMETER JdkHome
  手动指定 JDK 根目录（覆盖自动探测）

.PARAMETER AndroidJar
  手动指定 android.jar 路径（覆盖自动探测）

.PARAMETER Keystore
  手动指定签名用 keystore 文件路径（覆盖自动探测 / 自动生成；也支持环境变量 KEYSTORE）

.PARAMETER KeystorePass
  keystore 密码（默认取环境变量 KEYSTORE_PASS 或 android）

.PARAMETER KeyAlias
  签名密钥别名（默认取环境变量 KEY_ALIAS 或 androiddebugkey）

.PARAMETER KeyPass
  签名密钥密码（默认取环境变量 KEY_PASS，否则同 KeystorePass）

.EXAMPLE
  ./build.ps1
  ./build.ps1 -NdkPath D:\android-ndk-r26d
#>
param(
  [ValidateSet('legacy', 'api102', 'all')]
  [string]$Flavor       = 'legacy',
  [string]$NdkPath      = '',
  [string]$SdkRoot      = '',
  [string]$JdkHome      = '',
  [string]$AndroidJar   = '',
  [string]$Keystore     = '',
  [string]$KeystorePass = '',
  [string]$KeyAlias     = '',
  [string]$KeyPass      = ''
)
$ErrorActionPreference = 'Stop'

if (-not $Keystore -and $env:KEYSTORE) { $Keystore = $env:KEYSTORE }
if (-not $KeystorePass) { $KeystorePass = if ($env:KEYSTORE_PASS) { $env:KEYSTORE_PASS } else { 'android' } }
if (-not $KeyAlias)     { $KeyAlias     = if ($env:KEY_ALIAS)     { $env:KEY_ALIAS }     else { 'androiddebugkey' } }
if (-not $KeyPass)      { $KeyPass      = if ($env:KEY_PASS)      { $env:KEY_PASS }      else { $KeystorePass } }

# ── 0. 项目根目录（相对路径） ──────────────────────────────────────────
$PROJ = $PSScriptRoot
if (-not $PROJ) { $PROJ = (Get-Location).Path }
$build = Join-Path $PROJ 'build'

# ── 1. 探测 JDK（需要 Java 11+，d8 / apksigner 要求） ─────────────────
function Find-JdkHome {
  if ($JdkHome -and (Test-Path $JdkHome)) { return $JdkHome }

  # JAVA_HOME 环境变量
  if ($env:JAVA_HOME -and (Test-Path $env:JAVA_HOME)) { return $env:JAVA_HOME }

  # 从 PATH 中的 javac 推断
  $javacInPath = Get-Command javac -ErrorAction SilentlyContinue
  if ($javacInPath) {
    $candidate = Split-Path (Split-Path $javacInPath.Source)
    if (Test-Path (Join-Path $candidate 'bin/javac.exe')) { return $candidate }
  }

  # 常见安装路径
  foreach ($base in @($env:ProgramFiles, ${env:ProgramFiles(x86)}, $env:LOCALAPPDATA)) {
    if (-not $base) { continue }
    $found = Get-ChildItem $base -Directory -Filter 'jdk-*' -ErrorAction SilentlyContinue |
             Sort-Object Name -Descending | Select-Object -First 1
    if ($found -and (Test-Path (Join-Path $found.FullName 'bin/javac.exe'))) {
      return $found.FullName
    }
  }

  throw "JDK not found. Install JDK 11+ and set JAVA_HOME, or pass -JdkHome."
}

$JDKHOME = Find-JdkHome
$JDK     = Join-Path $JDKHOME 'bin'
$env:JAVA_HOME = $JDKHOME
$env:Path = "$JDK;" + $env:Path

$javac = Join-Path $JDK 'javac.exe'
$java  = Join-Path $JDK 'java.exe'
$jar   = Join-Path $JDK 'jar.exe'

# 验证 JDK 版本 >= 11
$jver = & $javac -version 2>&1 | ForEach-Object { $_.ToString() }
"JDK = $JDKHOME ($jver)"

# ── 2. 探测 Android SDK ──────────────────────────────────────────────
function Find-SdkRoot {
  if ($SdkRoot -and (Test-Path $SdkRoot)) { return $SdkRoot }
  if ($env:ANDROID_HOME -and (Test-Path $env:ANDROID_HOME)) { return $env:ANDROID_HOME }
  if ($env:ANDROID_SDK_ROOT -and (Test-Path $env:ANDROID_SDK_ROOT)) { return $env:ANDROID_SDK_ROOT }

  # 常见路径
  $candidates = @(
    (Join-Path $env:LOCALAPPDATA 'Android\Sdk'),
    'C:\Android\Sdk',
    $(if ($env:HOME) { Join-Path $env:HOME 'Android\Sdk' }),
    (Join-Path $env:USERPROFILE 'Tools\androidsdk'),
    'D:\Android\Sdk'
  )
  foreach ($c in $candidates) {
    if ($c -and (Test-Path $c)) { return $c }
  }

  # 尝试从 PATH 中的 aapt2/adb 推断
  foreach ($tool in @('aapt2', 'adb')) {
    $found = Get-Command $tool -ErrorAction SilentlyContinue
    if ($found) {
      # aapt2 在 build-tools/xx/，往上 2 层就是 SDK root
      return Split-Path (Split-Path (Split-Path $found.Source))
    }
  }

  return $null
}

$sdk = Find-SdkRoot

# ── 3. 定位 Build-Tools（d8, aapt2, zipalign, apksigner） ───────────
# 支持标准 SDK 布局（build-tools/34.0.0/）和非标准布局（直接放子目录）
function Find-BuildTools {
  param([string]$SdkRoot)

  if (-not $SdkRoot) { return $null }

  # 标准布局: SDK_ROOT/build-tools/<version>/
  $btDir = Join-Path $SdkRoot 'build-tools'
  if (Test-Path $btDir) {
    $latest = Get-ChildItem $btDir -Directory | Sort-Object Name -Descending | Select-Object -First 1
    if ($latest -and (Test-Path (Join-Path $latest.FullName 'aapt2.exe'))) {
      return $latest.FullName
    }
  }

  # 非标准布局: SDK_ROOT 下直接搜索含 aapt2.exe 的子目录（最多 2 层）
  $found = Get-ChildItem $SdkRoot -Directory -Depth 1 -ErrorAction SilentlyContinue |
           Where-Object { Test-Path (Join-Path $_.FullName 'aapt2.exe') } |
           Sort-Object Name -Descending |
           Select-Object -First 1
  if ($found) { return $found.FullName }

  return $null
}

$bt = Find-BuildTools $sdk
if (-not $bt) {
  throw "Android SDK build-tools not found. Install SDK and set ANDROID_HOME, or pass -SdkRoot."
}
"SDK = $sdk"
"Build-Tools = $bt"

$d8        = Join-Path $bt 'd8.bat'
$aapt2     = Join-Path $bt 'aapt2.exe'
$zipalign  = Join-Path $bt 'zipalign.exe'
$apksigner = Join-Path $bt 'apksigner.bat'

# 验证关键工具存在
foreach ($t in @($d8, $aapt2, $zipalign, $apksigner)) {
  if (-not (Test-Path $t)) { throw "Required tool not found: $t" }
}

# ── 4. 探测 android.jar ─────────────────────────────────────────────
function Find-AndroidJar {
  if ($AndroidJar -and (Test-Path $AndroidJar)) { return $AndroidJar }

  if ($sdk) {
    # 标准布局: platforms/android-34/android.jar
    foreach ($platName in @('platforms', 'plat', 'Platform')) {
      $platDir = Join-Path $sdk $platName
      if (Test-Path $platDir) {
        $jar = Get-ChildItem $platDir -Directory -ErrorAction SilentlyContinue |
               Sort-Object Name -Descending |
               ForEach-Object { Join-Path $_.FullName 'android.jar' } |
               Where-Object { Test-Path $_ } |
               Select-Object -First 1
        if ($jar) { return $jar }
      }
    }

    # 非标准布局: 直接搜索 android.jar
    $jar = Get-ChildItem $sdk -Recurse -Filter 'android.jar' -ErrorAction SilentlyContinue |
           Select-Object -First 1 -ExpandProperty FullName
    if ($jar) { return $jar }
  }

  throw "android.jar not found. Install Android SDK platform, or pass -AndroidJar."
}

$AndroidJar = Find-AndroidJar
"android.jar = $AndroidJar"

# ── 5. 探测 Android NDK ─────────────────────────────────────────────
function Find-Ndk {
  if ($NdkPath -and (Test-Path $NdkPath)) { return $NdkPath }

  # 环境变量
  if ($env:ANDROID_NDK_HOME -and (Test-Path $env:ANDROID_NDK_HOME)) { return $env:ANDROID_NDK_HOME }
  if ($env:NDK_HOME -and (Test-Path $env:NDK_HOME)) { return $env:NDK_HOME }

  # SDK Manager 安装的 NDK
  if ($sdk) {
    $ndkBundle = Join-Path $sdk 'ndk'
    if (Test-Path $ndkBundle) {
      $found = Get-ChildItem $ndkBundle -Directory | Sort-Object Name -Descending | Select-Object -First 1
      if ($found) { return $found.FullName }
    }
  }

  # 在项目目录及其祖先目录中搜索
  $dir = $PROJ
  for ($i = 0; $i -lt 4; $i++) {
    $found = Get-ChildItem $dir -Directory -Filter 'android-ndk-*' -ErrorAction SilentlyContinue |
             Sort-Object Name -Descending | Select-Object -First 1
    if ($found) { return $found.FullName }
    $parent = Split-Path $dir
    if ($parent -eq $dir) { break }
    $dir = $parent
  }

  # 常见全局路径
  foreach ($base in @($env:LOCALAPPDATA, 'D:\', 'C:\')) {
    if (-not $base) { continue }
    $found = Get-ChildItem $base -Directory -Filter 'android-ndk-*' -ErrorAction SilentlyContinue |
             Sort-Object Name -Descending | Select-Object -First 1
    if ($found) { return $found.FullName }
  }

  Write-Warning "Android NDK not found. Will reuse libantirecall.so from existing feishu-antirecall.apk (Java-only build). Install NDK for full native rebuild."
  return $null
}

$NDK = Find-Ndk
$clangpp = $null
if ($NDK) {
  $LLVM = Join-Path $NDK 'toolchains\llvm\prebuilt\windows-x86_64\bin'
  foreach ($cand in @('clang++.cmd','clang++.exe','clang++')) {
    $p = Join-Path $LLVM $cand
    if (Test-Path $p) { $clangpp = $p; break }
  }
  if (-not $clangpp) { Write-Warning "clang++ not found under $LLVM; falling back to reuse-so mode." }
  else { "NDK = $NDK"; "clang++ = $clangpp" }
}

# ── 6. Keystore（签名用） ───────────────────────────────────────────
function Find-OrCreate-Keystore {
  if ($Keystore -and (Test-Path $Keystore)) { return $Keystore }

  # 项目根目录下的 debug.keystore
  $localKs = Join-Path $PROJ 'debug.keystore'
  if (Test-Path $localKs) { return $localKs }

  # 自动生成一个 debug keystore
  $keytool = Join-Path $JDK 'keytool.exe'
  if (-not (Test-Path $keytool)) { throw "keytool not found at $keytool" }

  Write-Host "Generating debug keystore at $localKs ..."
  & $keytool -genkeypair -v `
      -keystore $localKs `
      -storepass $KeystorePass `
      -alias $KeyAlias `
      -keypass $KeyPass `
      -keyalg RSA `
      -keysize 2048 `
      -validity 10000 `
      -dname 'CN=Debug,O=Debug,C=US' 2>&1 | Out-Null

  if ($LASTEXITCODE) { throw "keytool failed" }
  if (Test-Path $localKs) { return $localKs }

  throw "Failed to create debug keystore. Pass -Keystore to specify one."
}

$KS = Find-OrCreate-Keystore
"Keystore = $KS (alias=$KeyAlias)"

# ── 构建开始（单主干双变体 legacy / api102 / all） ─────────────────────

$baseMf = Join-Path $PROJ 'app\src\main\AndroidManifest.xml'
$mfText = Get-Content -Raw -Encoding UTF8 $baseMf
$baseVc = [int]([regex]::Match($mfText, 'android:versionCode="(\d+)"').Groups[1].Value)
$baseVn = ([regex]::Match($mfText, 'android:versionName="([^"]+)"').Groups[1].Value) -replace '-api102$', ''
if (-not $baseVc -or -not $baseVn) { throw "Failed to parse versionCode/versionName from $baseMf" }

if (Test-Path $build) { Remove-Item $build -Recurse -Force }
New-Item -ItemType Directory -Force $build, "$build\native" | Out-Null

if ($clangpp) {
  Write-Host "`n== 0. NDK compile libantirecall.so (arm64-v8a, shared by all flavors) =="
  $njni = "$PROJ\native\jni"
  & $clangpp --target=aarch64-linux-android24 -fPIC -shared -O2 -fvisibility=hidden -fno-rtti -fno-exceptions -mno-outline-atomics -static-libstdc++ `
      '-Wl,-z,now' '-Wl,-z,relro' '-Wl,-z,noexecstack' '-Wl,--no-undefined' '-Wl,--pack-dyn-relocs=none' '-Wl,--hash-style=both' `
      -o "$build\native\libantirecall.so" "$njni\antirecall.cpp" "$njni\resign.cpp" "$njni\And64InlineHook.cpp" -llog -ldl -lm
  if ($LASTEXITCODE) { throw "ndk compile libantirecall failed" }
} else {
  Write-Host "`n== 0. (NDK 缺失) 复用现有 feishu-antirecall.apk 里的 libantirecall.so =="
  $releaseApk = Join-Path $PROJ 'feishu-antirecall.apk'
  if (-not (Test-Path $releaseApk)) { throw "NDK 未装且找不到可复用的 feishu-antirecall.apk" }
  Add-Type -AssemblyName System.IO.Compression.FileSystem
  $src = [System.IO.Compression.ZipFile]::OpenRead($releaseApk)
  try {
    $soEntry = $src.GetEntry('lib/arm64-v8a/libantirecall.so')
    if (-not $soEntry) { throw "no lib/arm64-v8a/libantirecall.so in $releaseApk" }
    [System.IO.Compression.ZipFileExtensions]::ExtractToFile($soEntry, "$build\native\libantirecall.so", $true)
  } finally { $src.Dispose() }
}
Copy-Item "$build\native\libantirecall.so" "$build\libantirecall.so" -Force
"libantirecall.so = $([math]::Round((Get-Item "$build\native\libantirecall.so").Length/1KB,1))KB"

function Write-ModuleBuild([string]$GenDir, [string]$Vn, [int]$Vc) {
  $pkgDir = Join-Path $GenDir 'com\chekayo\feishuantirecall'
  New-Item -ItemType Directory -Force $pkgDir | Out-Null
  @"
package com.chekayo.feishuantirecall;

final class ModuleBuild {
    static final String VERSION = "$Vn";
    static final int VERSION_CODE = $Vc;
    static final String BUILD = "$Vn-release";
    private ModuleBuild() {}
}
"@ | Set-Content -Encoding UTF8 (Join-Path $pkgDir 'ModuleBuild.java')
}

function Build-Legacy {
  $fdir = Join-Path $build 'legacy'
  $outApk = Join-Path $PROJ 'feishu-antirecall.apk'
  $vc = $baseVc; $vn = $baseVn
  New-Item -ItemType Directory -Force "$fdir\stubs", "$fdir\app", "$fdir\gen", "$fdir\res" | Out-Null

  Write-Host "`n== [legacy] 1. javac stubs (v$vn vc=$vc) =="
  $stubFiles = Get-ChildItem "$PROJ\stubs" -Recurse -Filter *.java | ForEach-Object { $_.FullName }
  & $javac --release 8 -d "$fdir\stubs" $stubFiles
  if ($LASTEXITCODE) { throw "javac legacy stubs failed" }

  Write-Host "== [legacy] 2. javac module =="
  Write-ModuleBuild "$fdir\gen" $vn $vc
  $srcFiles = @()
  $srcFiles += Get-ChildItem "$PROJ\app\src\main\java" -Recurse -Filter *.java | Where-Object { $_.Name -ne 'ModuleBuild.java' } | ForEach-Object { $_.FullName }
  $srcFiles += Get-ChildItem "$PROJ\app\src\legacy\java" -Recurse -Filter *.java | ForEach-Object { $_.FullName }
  $srcFiles += Get-ChildItem "$fdir\gen" -Recurse -Filter *.java | ForEach-Object { $_.FullName }
  $srcFiles | Set-Content -Encoding ascii "$fdir\src.list"
  & $javac -g -encoding UTF-8 -source 8 -target 8 -bootclasspath "$AndroidJar" -cp "$fdir\stubs" -d "$fdir\app" "@$fdir\src.list"
  if ($LASTEXITCODE) { throw "javac legacy module failed" }

  Write-Host "== [legacy] 3. d8 -> classes.dex =="
  Get-ChildItem "$fdir\app" -Recurse -Filter *.class | ForEach-Object { $_.FullName } | Set-Content -Encoding ascii "$fdir\d8_args.txt"
  $r8Jar = Join-Path $PROJ 'tools\r8.jar'
  if (Test-Path $r8Jar) {
    & $java -cp $r8Jar com.android.tools.r8.D8 --min-api 24 --no-desugaring --output "$fdir" "@$fdir\d8_args.txt"
  } else {
    & $d8 --min-api 24 --no-desugaring --output "$fdir" "@$fdir\d8_args.txt"
  }
  if ($LASTEXITCODE) { throw "d8 legacy failed" }

  Write-Host "== [legacy] 4. aapt2 + package + sign =="
  Copy-Item "$PROJ\app\src\main\res\*" "$fdir\res" -Recurse -Force
  Copy-Item "$PROJ\app\src\legacy\res\*" "$fdir\res" -Recurse -Force
  & $aapt2 compile --dir "$fdir\res" -o "$fdir\res.zip"
  if ($LASTEXITCODE) { throw "aapt2 compile legacy failed" }
  & $aapt2 link -o "$fdir\app-unsigned.apk" -I "$AndroidJar" `
      --manifest "$PROJ\app\src\main\AndroidManifest.xml" `
      -A "$PROJ\app\src\main\assets" -A "$PROJ\app\src\legacy\assets" `
      --min-sdk-version 24 --target-sdk-version 34 "$fdir\res.zip"
  if ($LASTEXITCODE) { throw "aapt2 link legacy failed" }

  Add-Type -AssemblyName System.IO.Compression.FileSystem
  $zip = [System.IO.Compression.ZipFile]::Open("$fdir\app-unsigned.apk", 'Update')
  try {
    [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, "$fdir\classes.dex", 'classes.dex') | Out-Null
    [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, "$build\native\libantirecall.so", 'lib/arm64-v8a/libantirecall.so') | Out-Null
  } finally { $zip.Dispose() }

  & $zipalign -p -f 4 "$fdir\app-unsigned.apk" "$fdir\app-aligned.apk"
  if ($LASTEXITCODE) { throw "zipalign legacy failed" }
  & $apksigner sign --ks "$KS" --ks-pass "pass:$KeystorePass" --ks-key-alias "$KeyAlias" --key-pass "pass:$KeyPass" --out $outApk "$fdir\app-aligned.apk"
  if ($LASTEXITCODE) { throw "apksigner legacy failed" }
  & $apksigner verify --print-certs $outApk 2>&1 | Select-Object -First 3
  "APK [legacy] = $outApk  size=$([math]::Round((Get-Item $outApk).Length/1KB,1))KB"

  if (Test-Path "$build\stubs") { Remove-Item "$build\stubs" -Recurse -Force }
  if (Test-Path "$build\app") { Remove-Item "$build\app" -Recurse -Force }
  Copy-Item "$fdir\stubs" "$build\stubs" -Recurse -Force
  Copy-Item "$fdir\app" "$build\app" -Recurse -Force
}

function Build-Api102 {
  $fdir = Join-Path $build 'api102'
  $outApk = Join-Path $PROJ 'feishu-antirecall-api102.apk'
  $vc = 1000 + $baseVc; $vn = "$baseVn-api102"
  $xapiAar = Join-Path $PROJ 'third_party\libxposed\api-102.0.0.aar'
  if (-not (Test-Path $xapiAar)) { throw "libxposed AAR not found: $xapiAar" }
  New-Item -ItemType Directory -Force "$fdir\stubs", "$fdir\libxposed", "$fdir\app", "$fdir\gen" | Out-Null

  Write-Host "`n== [api102] 1. extract api-102.0.0 + compile LambdaMetafactory stub (v$vn vc=$vc) =="
  Push-Location "$fdir\libxposed"
  try { & $jar -xf $xapiAar classes.jar } finally { Pop-Location }
  & $javac --release 8 -d "$fdir\stubs" "$PROJ\stubs\java\lang\invoke\LambdaMetafactory.java"
  if ($LASTEXITCODE) { throw "javac api102 stub failed" }

  Write-Host "== [api102] 2. javac module =="
  Write-ModuleBuild "$fdir\gen" $vn $vc
  $srcFiles = @()
  $srcFiles += Get-ChildItem "$PROJ\app\src\main\java" -Recurse -Filter *.java | Where-Object { $_.Name -ne 'ModuleBuild.java' } | ForEach-Object { $_.FullName }
  $srcFiles += Get-ChildItem "$PROJ\app\src\api102\java" -Recurse -Filter *.java | ForEach-Object { $_.FullName }
  $srcFiles += Get-ChildItem "$fdir\gen" -Recurse -Filter *.java | ForEach-Object { $_.FullName }
  $srcFiles | Set-Content -Encoding ascii "$fdir\src.list"
  & $javac -g -encoding UTF-8 -source 8 -target 8 -bootclasspath "$AndroidJar" -cp "$fdir\stubs;$fdir\libxposed\classes.jar" -d "$fdir\app" "@$fdir\src.list"
  if ($LASTEXITCODE) { throw "javac api102 module failed" }

  Write-Host "== [api102] 3. d8 -> classes.dex (min-api 29) =="
  Get-ChildItem "$fdir\app" -Recurse -Filter *.class | ForEach-Object { $_.FullName } | Set-Content -Encoding ascii "$fdir\d8_args.txt"
  & $d8 --min-api 29 --output "$fdir" "@$fdir\d8_args.txt"
  if ($LASTEXITCODE) { throw "d8 api102 failed" }

  Write-Host "== [api102] 4. aapt2 + package + sign =="
  $apiMf = (Get-Content -Raw -Encoding UTF8 "$PROJ\app\src\api102\AndroidManifest.xml") -replace '__API102_VC__', "$vc" -replace '__API102_VN__', $vn
  $apiMf | Set-Content -Encoding UTF8 "$fdir\AndroidManifest.xml"
  & $aapt2 compile --dir "$PROJ\app\src\main\res" -o "$fdir\res.zip"
  if ($LASTEXITCODE) { throw "aapt2 compile api102 failed" }
  & $aapt2 link -o "$fdir\app-unsigned.apk" -I "$AndroidJar" `
      --manifest "$fdir\AndroidManifest.xml" `
      -A "$PROJ\app\src\main\assets" `
      --min-sdk-version 29 --target-sdk-version 34 "$fdir\res.zip"
  if ($LASTEXITCODE) { throw "aapt2 link api102 failed" }

  $modProp = (Get-Content -Raw -Encoding UTF8 "$PROJ\app\src\api102\resources\META-INF\xposed\module.prop") -replace '__API102_VC__', "$vc" -replace '__API102_VN__', $vn
  $modProp | Set-Content -NoNewline -Encoding UTF8 "$fdir\module.prop"

  Add-Type -AssemblyName System.IO.Compression.FileSystem
  $zip = [System.IO.Compression.ZipFile]::Open("$fdir\app-unsigned.apk", 'Update')
  try {
    [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, "$fdir\classes.dex", 'classes.dex') | Out-Null
    [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, "$build\native\libantirecall.so", 'lib/arm64-v8a/libantirecall.so') | Out-Null
    [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, "$PROJ\app\src\api102\resources\META-INF\xposed\java_init.list", 'META-INF/xposed/java_init.list') | Out-Null
    [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, "$fdir\module.prop", 'META-INF/xposed/module.prop') | Out-Null
    [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, "$PROJ\app\src\api102\resources\META-INF\xposed\scope.list", 'META-INF/xposed/scope.list') | Out-Null
  } finally { $zip.Dispose() }

  & $zipalign -p -f 4 "$fdir\app-unsigned.apk" "$fdir\app-aligned.apk"
  if ($LASTEXITCODE) { throw "zipalign api102 failed" }
  & $apksigner sign --ks "$KS" --ks-pass "pass:$KeystorePass" --ks-key-alias "$KeyAlias" --key-pass "pass:$KeyPass" --out $outApk "$fdir\app-aligned.apk"
  if ($LASTEXITCODE) { throw "apksigner api102 failed" }
  & $apksigner verify --print-certs $outApk 2>&1 | Select-Object -First 3
  "APK [api102] = $outApk  size=$([math]::Round((Get-Item $outApk).Length/1KB,1))KB"
}

switch ($Flavor) {
  'legacy' { Build-Legacy }
  'api102' { Build-Api102 }
  'all'    { Build-Legacy; Build-Api102 }
}

Write-Host "`n== BUILD COMPLETE (flavor=$Flavor) =="
