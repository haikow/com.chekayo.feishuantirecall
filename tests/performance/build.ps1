param([Parameter(Mandatory=$true)][string]$SdkRoot)
$ErrorActionPreference='Stop'
$root=Resolve-Path "$PSScriptRoot/../.."
Push-Location $root
try {
  $tools=(Get-ChildItem "$SdkRoot/build-tools" -Directory | Sort-Object Name -Descending | Select-Object -First 1).FullName
  $platform=(Get-ChildItem "$SdkRoot/platforms/android-*/android.jar" | Sort-Object FullName -Descending | Select-Object -First 1).FullName
  $out="build/performance/run-"+[guid]::NewGuid().ToString("N").Substring(0,8)
  New-Item -ItemType Directory -Path "$out/src","$out/classes" | Out-Null
  $sources=@()
  foreach ($file in (Get-ChildItem "app/src/main/java","app/src/api102/java" -Filter *.java -File -Recurse)){
    if ($file.Name -in @('Config.java','ArchiveSync.java','HistoricalArchiveScanner.java')) {
      $src=Get-Content -Encoding utf8 -Raw -LiteralPath $file.FullName
      if ($file.Name -eq 'Config.java'){
        $src=$src.Replace('MODULE_PKG = "com.chekayo.feishuantirecall"','MODULE_PKG = "com.chekayo.feishuantirecall.perftest"')
        if (!$src.Contains('MODULE_PKG = "com.chekayo.feishuantirecall.perftest"')) {throw 'Config scope mismatch'}
      } elseif ($file.Name -eq 'ArchiveSync.java'){
        $src=$src.Replace('public static void requestPull(Context ctx) {','public static void requestPull(Context ctx) { if (ctx != null) return;')
        if (!$src.Contains('public static void requestPull(Context ctx) { if (ctx != null) return;')) {throw 'Unexpected requestPull signature'}
      } else {
        $mark='public static String fingerprint(File filesDir, ArchiveScope currentScope) {'
        if (!$src.Contains($mark)){throw 'Missing fingerprint method'}
        $src=$src.Replace($mark,$mark+' PerfActivity.record("scan");')
      }
      $path=Join-Path "$out/src" $file.Name
      [IO.File]::WriteAllText((Join-Path $root $path), $src, [Text.UTF8Encoding]::new($false))
      $sources+=$path
    } else { $sources+=$file.FullName }
  }
  $sources+='tests/performance/PerfActivity.java'
  $sources+='tests/performance/SettingsLifecycleTest.java'
  $sources+='tests/performance/MessagePeekTest.java'
  if (!(Test-Path 'build/api102/libxposed/classes.jar')) {throw 'Run build.ps1 -Flavor all first'}
  & javac -g -source 8 -target 8 -encoding UTF-8 -bootclasspath $platform -cp "build/api102/stubs;build/api102/libxposed/classes.jar" -d "$out/classes" $sources
  if($LASTEXITCODE){throw 'javac failed'}
  & jar cf "$out/test.jar" -C "$out/classes" .
  if($LASTEXITCODE){throw 'jar failed'}
  & "$tools/d8.bat" --min-api 29 --lib $platform --classpath 'build/api102/libxposed/classes.jar' --output $out "$out/test.jar"
  if($LASTEXITCODE){throw 'd8 failed'}
  & "$tools/aapt2.exe" compile --dir tests/performance/res -o "$out/test-res.zip"
  if($LASTEXITCODE){throw 'test resource compilation failed'}
  & "$tools/aapt2.exe" link -o "$out/app.apk" -I $platform --manifest tests/performance/AndroidManifest.xml --min-sdk-version 29 --target-sdk-version 34 build/api102/res.zip "$out/test-res.zip"
  if($LASTEXITCODE){throw 'aapt failed'}
  & jar uf "$out/app.apk" -C $out classes.dex
  if($LASTEXITCODE){throw 'pack failed'}
  & "$tools/zipalign.exe" -p -f 4 "$out/app.apk" "$out/aligned.apk"
  if($LASTEXITCODE){throw 'align failed'}
  if (!(Test-Path 'build/performance/perf.keystore')) {
    & keytool -genkeypair -keystore build/performance/perf.keystore -storepass android -alias perf -keypass android -keyalg RSA -keysize 2048 -validity 30 -dname 'CN=Local UI Test'
    if($LASTEXITCODE){throw 'test key generation failed'}
  }
  & "$tools/apksigner.bat" sign --ks build/performance/perf.keystore --ks-pass pass:android --ks-key-alias perf --out build/performance/perf.apk "$out/aligned.apk"
  if($LASTEXITCODE){throw 'test signing failed'}
  & "$tools/aapt.exe" dump badging build/performance/perf.apk | Select-String "^package:|^uses-permission:"
  if($LASTEXITCODE){throw 'APK inspection failed'}
} finally {Pop-Location}
