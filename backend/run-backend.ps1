[CmdletBinding()]
param(
    # Use this only when the Docker services are already running.
    [switch]$SkipInfrastructure,
    # Validate backend/.env and local prerequisites without starting services or NestJS.
    [switch]$CheckOnly
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

function Read-ProjectEnvFile {
    param(
        [Parameter(Mandatory = $true)]
        [string]$Path
    )

    if (-not (Test-Path -LiteralPath $Path -PathType Leaf)) {
        throw "Khong tim thay $Path. Hay sao chep .env.example thanh .env va dat cac gia tri local truoc khi chay backend."
    }

    $values = @{}
    $lineNumber = 0

    foreach ($line in [System.IO.File]::ReadAllLines($Path)) {
        $lineNumber++
        $trimmedLine = $line.Trim()

        if ([string]::IsNullOrWhiteSpace($trimmedLine) -or $trimmedLine.StartsWith('#')) {
            continue
        }

        $separatorIndex = $trimmedLine.IndexOf('=')
        if ($separatorIndex -lt 1) {
            throw "Dong $lineNumber trong .env khong dung dinh dang KEY=VALUE."
        }

        $key = $trimmedLine.Substring(0, $separatorIndex).Trim()
        $value = $trimmedLine.Substring($separatorIndex + 1).Trim()

        if ($key -notmatch '^[A-Za-z_][A-Za-z0-9_]*$') {
            throw "Ten bien '$key' tai dong $lineNumber trong .env khong hop le."
        }

        if ($value.Length -ge 2 -and (
                ($value.StartsWith('"') -and $value.EndsWith('"')) -or
                ($value.StartsWith("'") -and $value.EndsWith("'"))
            )) {
            $value = $value.Substring(1, $value.Length - 2)
        }

        $values[$key] = $value
    }

    return $values
}

function Get-RequiredEnvValue {
    param(
        [Parameter(Mandatory = $true)]
        [hashtable]$Values,
        [Parameter(Mandatory = $true)]
        [string]$Name
    )

    if (-not $Values.ContainsKey($Name) -or [string]::IsNullOrWhiteSpace([string]$Values[$Name])) {
        throw "Thieu bien $Name trong .env. Hay bo sung gia tri truoc khi chay backend."
    }

    return [string]$Values[$Name]
}

function Get-OptionalPort {
    param(
        [Parameter(Mandatory = $true)]
        [hashtable]$Values,
        [Parameter(Mandatory = $true)]
        [string]$Name,
        [Parameter(Mandatory = $true)]
        [int]$DefaultValue
    )

    $rawValue = if ($Values.ContainsKey($Name)) { [string]$Values[$Name] } else { [string]$DefaultValue }
    $parsedValue = 0

    if (-not [int]::TryParse($rawValue, [ref]$parsedValue) -or $parsedValue -lt 1 -or $parsedValue -gt 65535) {
        throw "Gia tri $Name trong .env phai la cong TCP hop le (1-65535)."
    }

    return $parsedValue
}

function Require-Command {
    param(
        [Parameter(Mandatory = $true)]
        [string]$Name,
        [Parameter(Mandatory = $true)]
        [string]$HelpText
    )

    if ($null -eq (Get-Command -Name $Name -ErrorAction SilentlyContinue)) {
        throw "Khong tim thay lenh '$Name'. $HelpText"
    }
}

function Test-LocalPortInUse {
    param(
        [Parameter(Mandatory = $true)]
        [int]$Port
    )

    $client = $null

    try {
        $client = New-Object System.Net.Sockets.TcpClient
        $connectTask = $client.ConnectAsync('127.0.0.1', $Port)

        return ($connectTask.Wait(250) -and $client.Connected)
    }
    catch {
        return $false
    }
    finally {
        if ($null -ne $client) {
            $client.Dispose()
        }
    }
}

function Wait-ForLocalPort {
    param(
        [Parameter(Mandatory = $true)]
        [int]$Port,
        [Parameter(Mandatory = $true)]
        [string]$ServiceName,
        [int]$TimeoutSeconds = 30
    )

    for ($attempt = 1; $attempt -le $TimeoutSeconds; $attempt++) {
        $client = $null

        try {
            $client = New-Object System.Net.Sockets.TcpClient
            $connectTask = $client.ConnectAsync('127.0.0.1', $Port)

            if ($connectTask.Wait(1000) -and $client.Connected) {
                return
            }
        }
        catch {
            # The container can still be starting. The timeout below gives it a short grace period.
        }
        finally {
            if ($null -ne $client) {
                $client.Dispose()
            }
        }

        Start-Sleep -Seconds 1
    }

    throw "$ServiceName chua nhan ket noi tai localhost:$Port sau $TimeoutSeconds giay. Hay kiem tra Docker Desktop va 'docker compose --env-file .env -f infra/docker-compose.yml logs'."
}

$backendDirectory = $PSScriptRoot
$envFile = Join-Path $backendDirectory '.env'
$composeFile = Join-Path $backendDirectory 'infra\docker-compose.yml'

if (-not (Test-Path -LiteralPath $composeFile -PathType Leaf)) {
    throw "Khong tim thay Docker Compose file: $composeFile"
}

if (-not (Test-Path -LiteralPath $backendDirectory -PathType Container)) {
    throw "Khong tim thay thu muc backend: $backendDirectory"
}

$localEnv = Read-ProjectEnvFile -Path $envFile
$databaseName = Get-RequiredEnvValue -Values $localEnv -Name 'POSTGRES_DB'
$databaseUser = Get-RequiredEnvValue -Values $localEnv -Name 'POSTGRES_USER'
$databasePassword = Get-RequiredEnvValue -Values $localEnv -Name 'POSTGRES_PASSWORD'
$postgresPort = Get-OptionalPort -Values $localEnv -Name 'POSTGRES_HOST_PORT' -DefaultValue 5434
$smtpHost = Get-RequiredEnvValue -Values $localEnv -Name 'CHATAPP_SMTP_HOST'
$smtpPort = Get-OptionalPort -Values $localEnv -Name 'CHATAPP_SMTP_PORT' -DefaultValue 587
$smtpUsername = Get-RequiredEnvValue -Values $localEnv -Name 'CHATAPP_SMTP_USERNAME'
$smtpPassword = Get-RequiredEnvValue -Values $localEnv -Name 'CHATAPP_SMTP_PASSWORD'
$smtpAuth = if ($localEnv.ContainsKey('CHATAPP_SMTP_AUTH')) { [string]$localEnv['CHATAPP_SMTP_AUTH'] } else { 'true' }
$smtpStartTls = if ($localEnv.ContainsKey('CHATAPP_SMTP_STARTTLS_ENABLE')) { [string]$localEnv['CHATAPP_SMTP_STARTTLS_ENABLE'] } else { 'true' }
$smtpStartTlsRequired = if ($localEnv.ContainsKey('CHATAPP_SMTP_STARTTLS_REQUIRED')) { [string]$localEnv['CHATAPP_SMTP_STARTTLS_REQUIRED'] } else { 'true' }

foreach ($setting in @(
        @{ Name = 'CHATAPP_SMTP_AUTH'; Value = $smtpAuth },
        @{ Name = 'CHATAPP_SMTP_STARTTLS_ENABLE'; Value = $smtpStartTls },
        @{ Name = 'CHATAPP_SMTP_STARTTLS_REQUIRED'; Value = $smtpStartTlsRequired }
    )) {
    $parsedBoolean = $false
    if (-not [bool]::TryParse($setting.Value, [ref]$parsedBoolean)) {
        throw "Gia tri $($setting.Name) trong .env phai la true hoac false."
    }
}
$backendPort = Get-OptionalPort -Values $localEnv -Name 'CHATAPP_PORT' -DefaultValue 8080

$nodeCommand = Get-Command -Name 'node' -ErrorAction SilentlyContinue
if ($null -eq $nodeCommand) {
    throw "Khong tim thay lenh 'node'. Cai Node.js 20.19 tro len va dam bao node co tren PATH."
}
$nodeExecutable = if ($nodeCommand.Source) { $nodeCommand.Source } else { $nodeCommand.Path }
$nodeVersionOutput = [string](& $nodeExecutable '--version')
if ($LASTEXITCODE -ne 0 -or $nodeVersionOutput.Trim() -notmatch '^v?(\d+\.\d+\.\d+)') {
    throw 'Khong doc duoc phien ban Node.js. Cai Node.js 20.19 tro len va dam bao node co tren PATH.'
}
$nodeVersion = [version]$Matches[1]
if ($nodeVersion -lt [version]'20.19.0') {
    throw "Node.js $nodeVersion khong du moi. Backend NestJS can Node.js 20.19 tro len."
}
Require-Command -Name 'pnpm' -HelpText 'Cai pnpm 11 va dam bao pnpm co tren PATH.'

# These values are installed only while the NestJS launcher is running, then the previous
# terminal values are restored. Nothing is written to persistent Windows settings.
$backendEnvironment = [ordered]@{
    CHATAPP_DB_URL      = "jdbc:postgresql://localhost:$postgresPort/$databaseName"
    CHATAPP_DB_USERNAME = $databaseUser
    CHATAPP_DB_PASSWORD = $databasePassword
    CHATAPP_SMTP_HOST   = $smtpHost
    CHATAPP_SMTP_PORT   = [string]$smtpPort
    CHATAPP_SMTP_USERNAME = $smtpUsername
    CHATAPP_SMTP_PASSWORD = $smtpPassword
    CHATAPP_SMTP_AUTH = $smtpAuth.ToLowerInvariant()
    CHATAPP_SMTP_STARTTLS_ENABLE = $smtpStartTls.ToLowerInvariant()
    CHATAPP_SMTP_STARTTLS_REQUIRED = $smtpStartTlsRequired.ToLowerInvariant()
    CHATAPP_PORT = [string]$backendPort
    CHATAPP_PROFILE = 'local'
}

if ($localEnv.ContainsKey('CHATAPP_VERIFICATION_CODE_PEPPER') -and
    -not [string]::IsNullOrWhiteSpace([string]$localEnv['CHATAPP_VERIFICATION_CODE_PEPPER'])) {
    $backendEnvironment['CHATAPP_VERIFICATION_CODE_PEPPER'] = [string]$localEnv['CHATAPP_VERIFICATION_CODE_PEPPER']
}

if ($CheckOnly) {
    Write-Host "Kiem tra cau hinh thanh cong: PostgreSQL localhost:$postgresPort/$databaseName; SMTP $smtpHost`:$smtpPort (credentials loaded)."
    Write-Host 'Khong in password va khong ghi bien moi truong vao Windows.'
    return
}

if (Test-LocalPortInUse -Port $backendPort) {
    throw "Cong localhost:$backendPort dang duoc su dung. Hay dung backend cu truoc khi chay launcher de tranh khoi dong hai backend cung mot cong."
}

if (-not $SkipInfrastructure) {
    Require-Command -Name 'docker' -HelpText 'Cai Docker Desktop, mo Docker Desktop va cho trang thai Engine la running.'

    Write-Host 'Khoi dong PostgreSQL local qua Docker Compose...'
    & docker compose --env-file $envFile -f $composeFile up -d postgres
    if ($LASTEXITCODE -ne 0) {
        throw 'Docker Compose khong khoi dong thanh cong. Xem thong bao ben tren de khac phuc.'
    }

    Write-Host "Dang cho PostgreSQL nhan ket noi tai localhost:$postgresPort..."
    Wait-ForLocalPort -Port $postgresPort -ServiceName 'PostgreSQL'
}

Write-Host 'Da nap cau hinh local tu .env (khong hien thi password).'
Write-Host "Dang chay NestJS tai http://localhost:$backendPort. Nhan Ctrl+C de dung backend."

$previousBackendEnvironment = @{}
foreach ($environmentEntry in $backendEnvironment.GetEnumerator()) {
    $environmentName = [string]$environmentEntry.Key
    $previousBackendEnvironment[$environmentName] = [System.Environment]::GetEnvironmentVariable($environmentName, 'Process')
    Set-Item -LiteralPath "Env:$environmentName" -Value ([string]$environmentEntry.Value)
}

Push-Location -LiteralPath $backendDirectory
try {
    $localNestCli = Join-Path $backendDirectory 'node_modules\.bin\nest.cmd'
    if (-not (Test-Path -LiteralPath $localNestCli -PathType Leaf)) {
        Write-Host 'Dang cai cac goi backend tu pnpm-lock.yaml...'
        & pnpm install --frozen-lockfile
        if ($LASTEXITCODE -ne 0) {
            throw "pnpm khong cai duoc cac goi backend (ma loi $LASTEXITCODE)."
        }
    }

    & pnpm run start:nest:dev
    if ($LASTEXITCODE -ne 0) {
        throw "NestJS ket thuc voi ma loi $LASTEXITCODE."
    }
}
finally {
    Pop-Location

    foreach ($environmentEntry in $backendEnvironment.GetEnumerator()) {
        $environmentName = [string]$environmentEntry.Key
        $previousValue = $previousBackendEnvironment[$environmentName]

        if ($null -eq $previousValue) {
            Remove-Item -LiteralPath "Env:$environmentName" -ErrorAction SilentlyContinue
        }
        else {
            Set-Item -LiteralPath "Env:$environmentName" -Value $previousValue
        }
    }
}
