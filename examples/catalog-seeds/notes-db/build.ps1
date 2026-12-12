# SPDX-License-Identifier: Apache-2.0
param(
    [Parameter(Mandatory=$true)][string]$ToolchainArchive,
    [Parameter(Mandatory=$true)][string]$OutputDirectory
)
$ErrorActionPreference='Stop'
$sourceRoot=[IO.Path]::GetFullPath($PSScriptRoot)
$repoRoot=[IO.Path]::GetFullPath((Join-Path $sourceRoot '../../..'))
$privateRoot=[IO.Path]::GetFullPath((Join-Path $repoRoot '.local'))+[IO.Path]::DirectorySeparatorChar
$destination=[IO.Path]::GetFullPath($OutputDirectory)
if(-not $destination.StartsWith($privateRoot,[StringComparison]::OrdinalIgnoreCase)){
    throw 'Build output must be a new dedicated directory under repository .local.'
}
if(Test-Path -LiteralPath $destination){throw 'Output already exists; select a fresh directory rather than overwrite it.'}
$pin=Get-Content -LiteralPath (Join-Path $sourceRoot 'toolchain.lock.json') -Raw | ConvertFrom-Json
$archive=[IO.Path]::GetFullPath($ToolchainArchive)
if((Get-Item -LiteralPath $archive).Length -ne $pin.size_bytes){throw 'Toolchain archive length mismatch.'}
if((Get-FileHash -LiteralPath $archive -Algorithm SHA256).Hash.ToLowerInvariant() -cne $pin.sha256){throw 'Toolchain archive digest mismatch.'}
# Extract only the authenticated official archive; reject escaping members first.
$members=@(& tar -tzf $archive)
if($LASTEXITCODE -ne 0){throw 'Cannot inspect toolchain archive.'}
foreach($member in $members){
    if($member.StartsWith('/') -or $member.Contains('\') -or $member.Contains(':') -or $member.Split('/') -contains '..'){
        throw 'Unexpected archive member path.'
    }
}
New-Item -ItemType Directory -Path $destination | Out-Null
$compilerRoot=Join-Path $destination 'toolchain'
New-Item -ItemType Directory -Path $compilerRoot | Out-Null
& tar -xzf $archive -C $compilerRoot
if($LASTEXITCODE -ne 0){throw 'Toolchain extraction failed.'}
$compiler=Join-Path $compilerRoot 'bin/rustc.exe'
if(-not (Test-Path -LiteralPath $compiler)){throw 'Official archive compiler is missing.'}
$version=@(& $compiler -vV)
if($LASTEXITCODE -ne 0){throw 'Compiler inspection failed.'}
$intermediate=Join-Path $destination 'intermediate'
New-Item -ItemType Directory -Path $intermediate | Out-Null
$common=@('--edition=2021','--target=wasm32-wasmer-wasi','-C','opt-level=s','-C','panic=abort','-C','codegen-units=1','-C','debuginfo=0',
    '--remap-path-prefix',($sourceRoot+'=/fixture'),'--remap-path-prefix',($compilerRoot+'=/toolchain'))
& $compiler @common --crate-name wasmdroid_notes_db --crate-type rlib (Join-Path $sourceRoot 'src/lib.rs') --out-dir $intermediate
if($LASTEXITCODE -ne 0){throw 'WASIX library compilation failed.'}
$wasm=Join-Path $destination 'wasmdroid-notes-db.wasm'
& $compiler @common -C lto=true --crate-name wasmdroid_notes_db_app (Join-Path $sourceRoot 'src/main.rs') --extern ('wasmdroid_notes_db='+ (Join-Path $intermediate 'libwasmdroid_notes_db.rlib')) -o $wasm
if($LASTEXITCODE -ne 0){throw 'WASIX command compilation failed.'}
$digest=(Get-FileHash -LiteralPath $wasm -Algorithm SHA256).Hash.ToLowerInvariant()
$reference='local.wasmdroid/sha256/'+$digest
$compose=[ordered]@{
    services=[ordered]@{
        db=[ordered]@{image=$reference;command=@('main','db','/data');volumes=@('data:/data')}
        web=[ordered]@{image=$reference;command=@('main','web');ports=@('8080');depends_on=@('db')}
    }
    volumes=@{data=@{}}
}
$compose | ConvertTo-Json -Depth 8 | Set-Content -LiteralPath (Join-Path $destination 'compose.imported.json') -Encoding utf8NoBOM
$sources=@('Cargo.toml','Cargo.lock','src/lib.rs','src/main.rs','index.html','toolchain.lock.json','build.ps1') | ForEach-Object {
    @{path=$_;sha256=(Get-FileHash -LiteralPath (Join-Path $sourceRoot $_) -Algorithm SHA256).Hash.ToLowerInvariant()}
}
[ordered]@{
    schema_version=1;android_verified=$false;artifact_format='raw_wasm';reference=$reference
    digest=('sha256:'+$digest);size_bytes=(Get-Item -LiteralPath $wasm).Length
    toolchain=$pin;compiler=$version;source_files=$sources
    limitations=@('Compilation is not execution acceptance.','No public registry/WebC packaging or curated promotion.','No Android filesystem/network/durability claim.')
} | ConvertTo-Json -Depth 8 | Set-Content -LiteralPath (Join-Path $destination 'build-receipt.json') -Encoding utf8NoBOM
Write-Output ('WASIX fixture compiled: sha256:'+$digest)
Write-Output ('Imported Compose fixture: '+(Join-Path $destination 'compose.imported.json'))
