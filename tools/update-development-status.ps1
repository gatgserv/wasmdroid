param(
    [Parameter(Mandatory=$true)]
    [ValidateSet('root','resource_restart_backend','catalog_updates_backend')]
    [string]$Agent,
    [Parameter(Mandatory=$true)]
    [string]$BodyFile
)
$ErrorActionPreference='Stop'
$repoRoot=[IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..'))
$statusPath=[IO.Path]::GetFullPath((Join-Path $repoRoot 'DEVELOPMENT-STATUS.md'))
$bodyPath=[IO.Path]::GetFullPath((Join-Path $repoRoot $BodyFile))
$boundary=$repoRoot.TrimEnd('\','/')+[IO.Path]::DirectorySeparatorChar
if(-not $bodyPath.StartsWith($boundary,[StringComparison]::OrdinalIgnoreCase)){
    throw 'Status input must stay within this repository.'
}
$body=[IO.File]::ReadAllText($bodyPath).Trim()
if($body.Length -eq 0 -or [Text.Encoding]::UTF8.GetByteCount($body) -gt 16384 -or $body.Contains('<!-- agent:')){
    throw 'Status body is empty, oversized or contains another agent marker.'
}
$mutex=[Threading.Mutex]::new($false,'Local\WasmDroidDevelopmentStatus')
$locked=$false
$temporary=$null
try{
    try{$locked=$mutex.WaitOne(5000)}catch [Threading.AbandonedMutexException]{$locked=$true}
    if(-not $locked){throw 'Another agent is updating status; retry this update.'}
    $document=[IO.File]::ReadAllText($statusPath)
    $start="<!-- agent:${Agent}:start -->"
    $end="<!-- agent:${Agent}:end -->"
    $from=$document.IndexOf($start,[StringComparison]::Ordinal)
    $to=$document.IndexOf($end,[StringComparison]::Ordinal)
    if($from -lt 0 -or $to -le $from){throw 'Agent section markers are missing or invalid.'}
    $stamp=[DateTime]::UtcNow.ToString('yyyy-MM-dd HH:mm:ss',[Globalization.CultureInfo]::InvariantCulture)+' UTC'
    $replacement=$start+"`n"+$body+"`n`nLast update: "+$stamp+"`n"+$end
    $updated=$document.Substring(0,$from)+$replacement+$document.Substring($to+$end.Length)
    $temporary=Join-Path $repoRoot ('.DEVELOPMENT-STATUS.'+[Guid]::NewGuid().ToString('N')+'.tmp')
    [IO.File]::WriteAllText($temporary,$updated,[Text.UTF8Encoding]::new($false))
    [IO.File]::Move($temporary,$statusPath,$true)
    $temporary=$null
    Write-Output "Updated ${Agent}: $stamp"
}finally{
    if($temporary -and [IO.Path]::GetDirectoryName($temporary) -eq $repoRoot -and [IO.File]::Exists($temporary)){
        [IO.File]::Delete($temporary)
    }
    if($locked){$mutex.ReleaseMutex()}
    $mutex.Dispose()
}
