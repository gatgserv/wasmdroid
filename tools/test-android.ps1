param(
    [Parameter(Mandatory = $true)][ValidatePattern('^[a-zA-Z0-9_.:-]+$')][string]$Serial,
    [string]$Abis = 'x86_64',
    [ValidateSet('true', 'false')][string]$RuntimeEnabled = 'true',
    [ValidateSet('debug', 'release')][string]$RustProfile = 'debug',
    [ValidateSet('cranelift', 'singlepass')][string]$Compiler = 'cranelift',
    [ValidateRange(30, 600)][int]$TimeoutSeconds = 180,
    [ValidatePattern('^[a-zA-Z0-9_.$,#]+$')][string]$TestClass = 'dev.wasmdroid.app.EngineBridgeTest',
    [switch]$SkipBuild,
    [ValidateSet('install','offline','device')][string]$IsolatedSuite,
    [switch]$NotesLive,
    [ValidateSet('install','offline','local')][string]$SqlitePhase,
    [string]$SqliteWebc,
    [string]$NotesDatabase
)
$ErrorActionPreference = 'Stop'
$appPackage='ro.atgserv.wasmdroid'
$gradleOptions = @()
if ($IsolatedSuite) {
    if (!$SkipBuild -or $SqlitePhase -or $NotesDatabase -or $NotesLive -or $RuntimeEnabled -ne 'true') {
        throw 'Use an independently built runtime-enabled acceptance APK pair with -SkipBuild -IsolatedSuite.'
    }
    $appPackage = if ($IsolatedSuite -eq 'device') { 'ro.atgserv.wasmtests' } else { 'ro.atgserv.wasmdroid.sqliteacceptance' }
}
if ($SqlitePhase) {
    if ($SkipBuild -or $NotesLive -or $PSBoundParameters.ContainsKey('TestClass') -or $RuntimeEnabled -ne 'true') {
        throw 'SQLite acceptance builds and selects its own runtime-enabled test.'
    }
    $appPackage += '.sqliteacceptance'
    $gradleOptions += "-PwasmdroidSqliteAcceptance=$SqlitePhase"
    $TestClass = switch ($SqlitePhase) {
        install { 'dev.wasmdroid.app.SqliteRegistryAcceptanceTest#installFromRegistry' }
        offline { 'dev.wasmdroid.app.SqliteRegistryAcceptanceTest#executeWithoutInternetPermission' }
        local { 'dev.wasmdroid.app.SqliteRegistryAcceptanceTest#importLocalDocumentWithoutInternet' }
    }
}
if ($SqlitePhase -eq 'local') {
    if (!$SqliteWebc -or (Get-FileHash -LiteralPath $SqliteWebc).Hash -ne '435044351ae60f7fd07ff97c1cac083f1e46d43bd9bc811b249bb376ee328725') {
        throw 'Local SQLite acceptance requires -SqliteWebc pointing to the pinned SQLite v2 container.'
    }
    $SqliteWebc = (Resolve-Path -LiteralPath $SqliteWebc).Path
} elseif ($SqliteWebc) { throw '-SqliteWebc belongs to -SqlitePhase local' }
if ($NotesDatabase) {
    if ($SkipBuild -or $NotesLive -or $SqlitePhase -or $PSBoundParameters.ContainsKey('TestClass') -or $RuntimeEnabled -ne 'true') {
        throw 'Notes Database requires its own runtime-enabled build and instrumentation selection.'
    }
    $pin = '7afb85df182a15bae892c375ae23f642e425e5b818d677513964a27a05a7bb5a'
    if ((Get-FileHash -LiteralPath $NotesDatabase -Algorithm SHA256).Hash -ne $pin) { throw 'Incorrect Notes DB module' }
    $assets = Join-Path (Split-Path -Parent $PSScriptRoot) '.local/notes-acceptance'
    New-Item -ItemType Directory -Force -Path $assets | Out-Null
    Copy-Item -LiteralPath $NotesDatabase -Destination (Join-Path $assets 'notes-db-test.wasm')
    Copy-Item -LiteralPath (Join-Path $PSScriptRoot '../examples/catalog-seeds/notes-db/compose.imported.json') -Destination $assets
    $gradleOptions += '-PwasmdroidNotesDatabase=true'
    $TestClass = 'dev.wasmdroid.app.ProjectAcceptanceTest#privateNotesDatabase'
}
$notesClass='dev.wasmdroid.app.NotesRecipeAcceptanceTest'
if($NotesLive -and $TestClass -ne $notesClass){
    throw '-NotesLive is scoped to the explicit NotesRecipeAcceptanceTest class.'
}
if($TestClass -eq $notesClass -and -not $NotesLive){
    throw 'The Notes acceptance downloads a public package and creates test-owned applications; select -NotesLive explicitly.'
}
$repo = Split-Path -Parent $PSScriptRoot
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } elseif ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT } else { Join-Path $env:LOCALAPPDATA 'Android\Sdk' }
$adb = Join-Path $sdk 'platform-tools\adb.exe'
function Remove-SqliteAcceptanceFixture {
    # These two package IDs belong solely to this test. Scope removal to the
    # current Android user. A fresh install must download the real WebC again.
    foreach ($fixture in @('ro.atgserv.wasmdroid.sqliteacceptance.test', 'ro.atgserv.wasmdroid.sqliteacceptance')) {
        $installed = & $adb -s $Serial shell pm list packages --user current $fixture
        if ($LASTEXITCODE -ne 0) { throw 'Could not inspect the SQLite acceptance fixture' }
        if ($installed -contains "package:$fixture") {
            $removed = & $adb -s $Serial shell pm uninstall --user current $fixture
            if ($LASTEXITCODE -ne 0 -or $removed -notcontains 'Success') { throw "Could not remove $fixture" }
        }
    }
}
Push-Location $repo
try {
    if (-not $SkipBuild) {
        & ./android/gradlew.bat -p android :app:assembleDebug :app:assembleDebugAndroidTest "-PwasmdroidAbis=$Abis" "-PwasmdroidRuntime=$RuntimeEnabled" "-PwasmdroidRustProfile=$RustProfile" "-PwasmdroidCompiler=$Compiler" @gradleOptions
        if ($LASTEXITCODE -ne 0) { throw 'Android build failed' }
    }
    if ($SkipBuild) {
        # Inspect actual prebuilt files before either install. Prevent accidental cross-install
        # when switching between the standard debug package and a dedicated acceptance build.
        $aapt = Join-Path $sdk 'build-tools/36.0.0/aapt2.exe'
        $built = @(
            @{ file='android/app/build/outputs/apk/debug/app-debug.apk'; id=$appPackage },
            @{ file='android/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk'; id="$appPackage.test" }
        )
        foreach ($item in $built) {
            $badging = & $aapt dump badging $item.file
            if ($LASTEXITCODE -ne 0 -or !($badging -match ("^package: name='" + [regex]::Escape($item.id) + "'"))) {
                throw 'Prebuilt package does not match the selected test mode.'
            }
            if ($IsolatedSuite -and $item.id -eq $appPackage) {
                $online = [bool]($badging -match "^uses-permission: name='android.permission.INTERNET'")
                if ($online -ne ($IsolatedSuite -ne 'offline')) { throw 'Unexpected Internet permission for this suite.' }
            }
        }
        $tree = & $aapt dump xmltree --file AndroidManifest.xml $built[1].file
        if ($LASTEXITCODE -ne 0 -or !($tree -match ('android:targetPackage\([^)]+\)="' + [regex]::Escape($appPackage) + '"'))) {
            throw 'Unexpected instrumentation target.'
        }
    }
    & $adb -s $Serial get-state
    if ($LASTEXITCODE -ne 0) { throw "Selected device $Serial is unavailable" }
    $installOptions = @()
    if ($SqlitePhase -or $IsolatedSuite) { $installOptions = @('--user', 'current') }
    if ($SqlitePhase -in @('install', 'local')) { Remove-SqliteAcceptanceFixture }
    foreach ($apk in @('android\app\build\outputs\apk\debug\app-debug.apk', 'android\app\build\outputs\apk\androidTest\debug\app-debug-androidTest.apk')) {
        & $adb -s $Serial install -r -t @installOptions $apk
        if ($LASTEXITCODE -ne 0) { throw "APK installation failed on $Serial" }
    }
    $results = Join-Path $repo '.local\test-results'
    if ($SqlitePhase -eq 'local') {
        $staged = '/data/local/tmp/wasmdroid-sqlite-' + [guid]::NewGuid().ToString('N') + '.webc'
        try {
            & $adb -s $Serial push $SqliteWebc $staged
            if ($LASTEXITCODE) { throw 'Could not stage the test document' }
            & $adb -s $Serial shell run-as $appPackage cp $staged sqlite-source.webc
            if ($LASTEXITCODE) { throw 'Could not deliver the test document' }
        } finally { & $adb -s $Serial shell rm -f $staged }
    }
    New-Item -ItemType Directory -Path $results -Force | Out-Null
    $safeSerial = $Serial -replace '[^a-zA-Z0-9_-]', '_'
    $stdout = Join-Path $results "$safeSerial.stdout.txt"
    $stderr = Join-Path $results "$safeSerial.stderr.txt"
    # Direct serial-targeted instrumentation avoids Gradle probing unrelated devices.
    $instrumentationArguments=@('-s', $Serial, 'shell', 'am', 'instrument', '-w', '-r', '-e', 'class', $TestClass, '-e', 'timeout_msec', ($TimeoutSeconds * 1000).ToString())
    if($NotesLive){$instrumentationArguments+=@('-e','wasmdroidNotesLive','true')}
    if($IsolatedSuite -in @('install','offline')){$instrumentationArguments+=@('-e','wasmdroidSqlitePhase',$IsolatedSuite)}
    if($SqlitePhase){$instrumentationArguments+=@('-e','wasmdroidSqlitePhase',$SqlitePhase)}
    $instrumentationArguments+="${appPackage}.test/androidx.test.runner.AndroidJUnitRunner"
    $runner = Start-Process -FilePath $adb -ArgumentList $instrumentationArguments -WindowStyle Hidden -PassThru -RedirectStandardOutput $stdout -RedirectStandardError $stderr
    # Retain the process handle so Windows PowerShell can retrieve ExitCode after exit.
    $null = $runner.Handle
    $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
    while (-not $runner.WaitForExit(1000)) {
        if ((Get-Date) -gt $deadline) {
            $runner.Kill()
            & $adb -s $Serial shell am force-stop $appPackage
            throw "WasmDroid instrumentation exceeded $TimeoutSeconds seconds; see $stdout"
        }
    }
    $runner.WaitForExit()
    $output = Get-Content -LiteralPath $stdout -Raw
    Write-Output $output
    $errors = Get-Content -LiteralPath $stderr -Raw
    if ($errors) { Write-Output $errors }
    $exitCode = $runner.ExitCode
    if ($null -eq $exitCode) { throw 'Unable to retrieve instrumentation process exit code' }
    $unexpectedSkip = $RuntimeEnabled -eq 'true' -and $output -match 'INSTRUMENTATION_STATUS_CODE: -[34]'
    if ($exitCode -ne 0 -or $output -notmatch 'OK \(\d+ tests?\)' -or $output -match 'FAILURES!!!|INSTRUMENTATION_FAILED' -or $unexpectedSkip) {
        throw "WasmDroid device tests failed; see $stdout"
    }
    Write-Output "WasmDroid instrumentation passed (ADB exit code $exitCode)."
    if ($SqlitePhase -in @('offline', 'local')) { Remove-SqliteAcceptanceFixture }
} finally { Pop-Location }
