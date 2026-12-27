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

    function Get-Text([string]$Address) {
        $content = (Invoke-WebRequest -UseBasicParsing -Uri $Address).Content
        if ($content -is [byte[]]) { return [Text.Encoding]::ASCII.GetString($content) }
        return $content
    }

    # GitHub answers only 60 lookups an hour from one address, but always serves the files of the latest release.
    function Get-LatestTag {
        try {
            return (Invoke-RestMethod "https://api.github.com/repos/$Repo/releases/latest").tag_name
        } catch {
            Write-Verbose 'GitHub did not answer the lookup'
        }
        if ((Get-Text "https://github.com/$Repo/releases/latest/download/SHA256SUMS") -match 'jtak-server-([0-9.]+)\.jar') { return 'v' + $Matches[1] }
        throw "could not find a JTAK Server release at https://github.com/$Repo/releases"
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
                $tag = Get-LatestTag
            }
            $version = $tag.TrimStart('v')
            $base = "https://github.com/$Repo/releases/download/$tag"
            $sums = Get-Text "$base/SHA256SUMS"
            # PowerShell can run emulated on Windows on Arm, so the operating system's architecture decides.
            $os = $env:PROCESSOR_ARCHITEW6432
            if (-not $os) { $os = $env:PROCESSOR_ARCHITECTURE }
            try { $os = [Runtime.InteropServices.RuntimeInformation]::OSArchitecture.ToString() } catch { }
            $arch = if ($os -match 'arm64') { 'aarch64' } else { 'x64' }
            if ($arch -eq 'aarch64' -and $sums -notmatch "jtak-$version-windows-aarch64\.zip") { $arch = 'x64' }
            $asset = "jtak-$version-windows-$arch.zip"
            Write-Host "Downloading JTAK Server $version for windows-$arch"
            Invoke-WebRequest -UseBasicParsing -Uri "$base/$asset" -OutFile $archive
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

        if (Get-ScheduledTask -TaskName 'JTAK Server' -ErrorAction SilentlyContinue) {
            Stop-ScheduledTask -TaskName 'JTAK Server' -ErrorAction SilentlyContinue
        }
        $old = @(Get-CimInstance Win32_Process -Filter "Name = 'java.exe' OR Name = 'javaw.exe'" |
            Where-Object { $_.CommandLine -like "*$Prefix*" })
        foreach ($p in $old) { Stop-Process -Id $p.ProcessId -Force -ErrorAction SilentlyContinue }
        foreach ($p in $old) { Wait-Process -Id $p.ProcessId -Timeout 30 -ErrorAction SilentlyContinue }
        # Windows can hold the old runtime's files for a moment after its process exits.
        for ($i = 0; (Test-Path $Prefix) -and $i -lt 30; $i++) {
            try { Remove-Item -Recurse -Force $Prefix -ErrorAction Stop } catch { if ($i -eq 29) { throw }; Start-Sleep -Seconds 1 }
        }
        Move-Item $src.FullName $Prefix

        $bin = Join-Path $Prefix 'bin'
        $path = [Environment]::GetEnvironmentVariable('Path', 'Machine')
        if (($path -split ';') -notcontains $bin) {
            [Environment]::SetEnvironmentVariable('Path', "$path;$bin", 'Machine')
        }
        # Windows gives the new command only to windows opened later, so this one is told here.
        if (($env:Path -split ';') -notcontains $bin) { $env:Path = "$env:Path;$bin" }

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
