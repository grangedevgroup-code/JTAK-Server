# Installs or upgrades JTAK Server on Windows and starts it at boot.
# Runs in its own scope so piping it into iex leaves the caller's window and settings alone.
& {
    $ErrorActionPreference = 'Stop'
    $ProgressPreference = 'SilentlyContinue'

    $Repo = if ($env:JTAK_REPO) { $env:JTAK_REPO } else { 'grangedevgroup-code/JTAK-Server' }
    $Prefix = Join-Path $env:ProgramFiles 'JTAK'

    function Test-Admin {
        $id = [Security.Principal.WindowsIdentity]::GetCurrent()
        return (New-Object Security.Principal.WindowsPrincipal($id)).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
    }

    if (-not (Test-Admin)) {
        if ($PSCommandPath) {
            Start-Process -FilePath 'powershell.exe' -Verb RunAs -Wait -ArgumentList (@('-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', $PSCommandPath) + $args)
            exit $LASTEXITCODE
        }
        throw 'Run this installer from an administrator PowerShell window.'
    }

    [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
    $work = Join-Path ([IO.Path]::GetTempPath()) ("jtak-install-" + [Guid]::NewGuid().ToString('N'))
    New-Item -ItemType Directory -Path $work | Out-Null
    try {
        $archive = Join-Path $work 'jtak.zip'
        if ($env:JTAK_ARCHIVE) {
            Copy-Item $env:JTAK_ARCHIVE $archive
        } else {
            if ($env:JTAK_VERSION -and $env:JTAK_VERSION -ne 'latest') {
                $tag = 'v' + $env:JTAK_VERSION.TrimStart('v')
            } else {
                $tag = (Invoke-RestMethod "https://api.github.com/repos/$Repo/releases/latest").tag_name
            }
            $version = $tag.TrimStart('v')
            $asset = "jtak-$version-windows-x64.zip"
            $base = "https://github.com/$Repo/releases/download/$tag"
            Write-Host "Downloading JTAK Server $version for windows-x64"
            Invoke-WebRequest -UseBasicParsing -Uri "$base/$asset" -OutFile $archive
            $sums = (Invoke-WebRequest -UseBasicParsing -Uri "$base/SHA256SUMS").Content
            if ($sums -is [byte[]]) { $sums = [Text.Encoding]::ASCII.GetString($sums) }
            $line = ($sums -split "`n") | Where-Object { $_ -match ("\s\*?" + [Regex]::Escape($asset) + "\s*$") } | Select-Object -First 1
            if (-not $line) { throw "no checksum published for $asset" }
            $want = ($line -split '\s+')[0].ToLower()
            $got = (Get-FileHash -Algorithm SHA256 $archive).Hash.ToLower()
            if ($got -ne $want) { throw "checksum mismatch for $asset" }
        }

        $x = Join-Path $work 'x'
        Expand-Archive -Path $archive -DestinationPath $x
        $src = Get-ChildItem -Path $x -Directory | Select-Object -First 1
        if (-not (Test-Path (Join-Path $src.FullName 'lib\jtak-server.jar'))) { throw 'the archive does not contain JTAK Server' }

        $ErrorActionPreference = 'Continue'
        & (Join-Path $env:SystemRoot 'System32\schtasks.exe') /End /TN 'JTAK Server' 2>&1 | Out-Null
        $ErrorActionPreference = 'Stop'
        Get-CimInstance Win32_Process -Filter "Name = 'java.exe'" |
            Where-Object { $_.CommandLine -like "*$Prefix*jtak-server.jar*" } |
            ForEach-Object { Stop-Process -Id $_.ProcessId -Force }
        if (Test-Path $Prefix) { Remove-Item -Recurse -Force $Prefix }
        Move-Item $src.FullName $Prefix

        $bin = Join-Path $Prefix 'bin'
        $path = [Environment]::GetEnvironmentVariable('Path', 'Machine')
        if (($path -split ';') -notcontains $bin) {
            [Environment]::SetEnvironmentVariable('Path', "$path;$bin", 'Machine')
        }

        Write-Host "Installed JTAK Server $((Get-Content (Join-Path $Prefix 'VERSION')).Trim()) into $Prefix"
        $extra = @()
        if ($env:JTAK_ADDRESS) { $extra += @('--address', $env:JTAK_ADDRESS) }
        if ($env:JTAK_TAILSCALE) { $extra += @('--tailscale', $env:JTAK_TAILSCALE) }
        if ($env:JTAK_TAILSCALE_HOSTNAME) { $extra += @('--tailscale-hostname', $env:JTAK_TAILSCALE_HOSTNAME) }
        if ($env:JTAK_ZEROTIER) { $extra += @('--zerotier', $env:JTAK_ZEROTIER) }
        & (Join-Path $bin 'jtak.cmd') install @args @extra
    } finally {
        Remove-Item -Recurse -Force $work -ErrorAction SilentlyContinue
    }
} @args
if ($PSCommandPath) { exit $LASTEXITCODE }
