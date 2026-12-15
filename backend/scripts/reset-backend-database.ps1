<#
.SYNOPSIS
    Xoa du lieu ung dung trong PostgreSQL local cua ChatAppAndroid.
.DESCRIPTION
    Doc ket noi tu .env, chi ket noi qua 127.0.0.1 va xoa dong trong cac bang ung dung public.
    Dat lai sequence, giu nguyen schema, lich su Flyway va kho luu tru V24/V25.
    Mac dinh PowerShell hoi xac nhan.
.EXAMPLE
    .\scripts\reset-backend-database.ps1
.EXAMPLE
    .\scripts\reset-backend-database.ps1 -WhatIf
#>
[CmdletBinding(SupportsShouldProcess = $true, ConfirmImpact = 'High')]
param()

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

function Read-ProjectEnvironment {
    param([Parameter(Mandatory = $true)][string]$Path)

    if (-not (Test-Path -LiteralPath $Path -PathType Leaf)) {
        throw "Khong tim thay $Path. Hay tao .env tu .env.example truoc."
    }

    $values = @{}
    foreach ($line in [System.IO.File]::ReadAllLines($Path)) {
        $trimmedLine = $line.Trim()
        if ([string]::IsNullOrWhiteSpace($trimmedLine) -or $trimmedLine.StartsWith('#')) {
            continue
        }

        $separatorIndex = $trimmedLine.IndexOf('=')
        if ($separatorIndex -lt 1) {
            continue
        }

        $key = $trimmedLine.Substring(0, $separatorIndex).Trim()
        if ($key -notin @('POSTGRES_DB', 'POSTGRES_USER', 'POSTGRES_PASSWORD', 'POSTGRES_HOST_PORT')) {
            continue
        }

        $value = $trimmedLine.Substring($separatorIndex + 1).Trim()
        if ($value.Length -ge 2 -and (
                ($value.StartsWith('"') -and $value.EndsWith('"')) -or
                ($value.StartsWith("'") -and $value.EndsWith("'"))
            )) {
            $value = $value.Substring(1, $value.Length - 2)
        }

        $values[$key] = $value
    }

    foreach ($requiredName in @('POSTGRES_DB', 'POSTGRES_USER', 'POSTGRES_PASSWORD')) {
        if (-not $values.ContainsKey($requiredName) -or [string]::IsNullOrWhiteSpace([string]$values[$requiredName])) {
            throw "Thieu $requiredName trong .env."
        }
    }

    if (-not $values.ContainsKey('POSTGRES_HOST_PORT') -or [string]::IsNullOrWhiteSpace([string]$values['POSTGRES_HOST_PORT'])) {
        $values['POSTGRES_HOST_PORT'] = '5434'
    }

    $port = 0
    if (-not [int]::TryParse([string]$values['POSTGRES_HOST_PORT'], [ref]$port) -or $port -lt 1 -or $port -gt 65535) {
        throw 'POSTGRES_HOST_PORT trong .env phai la cong TCP hop le (1-65535).'
    }
    $values['POSTGRES_HOST_PORT'] = $port

    return $values
}

function Invoke-LocalPsql {
    param(
        [Parameter(Mandatory = $true)][string]$Database,
        [Parameter(Mandatory = $true)][string]$Sql
    )

    # Windows PowerShell treats PostgreSQL notices on stderr as errors.
    # Capture them and use the psql exit code to determine success.
    $ErrorActionPreference = 'Continue'
    $output = & $script:PsqlExecutable `
        -X `
        -w `
        -q `
        -A `
        -t `
        -F '|' `
        -v 'ON_ERROR_STOP=1' `
        -h '127.0.0.1' `
        -p ([string]$script:DatabasePort) `
        -U $script:DatabaseUser `
        -d $Database `
        -c $Sql 2>&1

    $exitCode = $LASTEXITCODE
    if ($exitCode -ne 0) {
        $details = ($output | ForEach-Object { [string]$_ }) -join ' '
        throw "psql that bai (ma $exitCode). Kiem tra PostgreSQL local va .env. $details"
    }

    return (($output | ForEach-Object { [string]$_ }) -join [Environment]::NewLine).Trim()
}

$projectRoot = Split-Path -Parent $PSScriptRoot
$environment = Read-ProjectEnvironment -Path (Join-Path $projectRoot '.env')
$script:DatabaseName = [string]$environment['POSTGRES_DB']
$script:DatabaseUser = [string]$environment['POSTGRES_USER']
$script:DatabasePort = [int]$environment['POSTGRES_HOST_PORT']

foreach ($identifier in @($script:DatabaseName, $script:DatabaseUser)) {
    if ($identifier -notmatch '^[A-Za-z_][A-Za-z0-9_]*$') {
        throw 'POSTGRES_DB va POSTGRES_USER trong .env phai la ten PostgreSQL don gian hop le.'
    }
}

$psqlCommand = Get-Command -Name 'psql' -ErrorAction SilentlyContinue
if ($null -eq $psqlCommand) {
    throw 'Khong tim thay psql. Hay cai PostgreSQL client tools hoac them psql vao PATH.'
}
$script:PsqlExecutable = $psqlCommand.Source

$previousPgPassword = [Environment]::GetEnvironmentVariable('PGPASSWORD', 'Process')
[Environment]::SetEnvironmentVariable('PGPASSWORD', [string]$environment['POSTGRES_PASSWORD'], 'Process')

try {
    $identitySql = @'
SELECT current_database() || '|' || current_user || '|' || pg_get_userbyid(datdba)
FROM pg_database
WHERE datname = current_database();
'@
    $identity = Invoke-LocalPsql -Database $script:DatabaseName -Sql $identitySql
    $identityParts = $identity -split '\|', 3
    if ($identityParts.Count -ne 3 -or
        $identityParts[0] -ne $script:DatabaseName -or
        $identityParts[1] -ne $script:DatabaseUser -or
        $identityParts[2] -ne $script:DatabaseUser) {
        throw "Database local khong khop cau hinh mong doi. Ket qua nhan dang: $identity"
    }

    $flywayTable = Invoke-LocalPsql -Database $script:DatabaseName -Sql "SELECT COALESCE(to_regclass('public.flyway_schema_history')::text, 'missing');"
    if ($flywayTable -ne 'flyway_schema_history') {
        throw "Khong tim thay bang Flyway trong database '$($script:DatabaseName)'; dung lai de tranh xoa nham database khac."
    }

    $unexpectedSchemasSql = @'
SELECT COALESCE(string_agg(DISTINCT n.nspname::text, ',' ORDER BY n.nspname::text), '')
FROM pg_catalog.pg_class c
JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
WHERE c.relkind IN ('r', 'p')
  AND n.nspname NOT IN (
      'public', 'information_schema', 'chat_before_unified_encryption', 'chat_before_single_group_key'
  )
  AND n.nspname !~ '^pg_';
'@
    $unexpectedSchemas = Invoke-LocalPsql -Database $script:DatabaseName -Sql $unexpectedSchemasSql
    if (-not [string]::IsNullOrWhiteSpace($unexpectedSchemas)) {
        throw "Phat hien schema chua nam trong pham vi reset ($unexpectedSchemas). Script dung lai de tranh bo sot du lieu."
    }

    $latestMigration = Invoke-LocalPsql -Database $script:DatabaseName -Sql "SELECT COALESCE((SELECT version FROM public.flyway_schema_history WHERE success ORDER BY installed_rank DESC LIMIT 1), 'none');"
    $target = "PostgreSQL local 127.0.0.1:$($script:DatabasePort)/$($script:DatabaseName), owner $($script:DatabaseUser)"
    Write-Host "Da xac nhan dung database local; Flyway migration moi nhat: $latestMigration."

    if (-not $PSCmdlet.ShouldProcess($target, 'Xoa du lieu ung dung public va dat lai sequence. Giu schema, lich su Flyway va kho luu tru V24/V25.')) {
        return
    }

    $resetSql = @'
BEGIN;
SET LOCAL lock_timeout = '15s';
DO $reset$
DECLARE
    table_list text;
    table_count bigint;
BEGIN
    SELECT string_agg(format('%I.%I', n.nspname, c.relname), ', ' ORDER BY n.nspname, c.relname),
           count(*)
      INTO table_list, table_count
      FROM pg_class c
      JOIN pg_namespace n ON n.oid = c.relnamespace
     WHERE n.nspname = 'public'
       AND c.relkind IN ('r', 'p')
       AND NOT c.relispartition
       AND c.relname <> 'flyway_schema_history';

    IF table_list IS NOT NULL THEN
        EXECUTE 'TRUNCATE TABLE ' || table_list || ' RESTART IDENTITY RESTRICT';
    END IF;

    RAISE NOTICE 'Truncated % application table(s).', table_count;
END
$reset$;

DO $verify$
DECLARE
    t record;
    remaining_rows bigint;
    table_count bigint := 0;
BEGIN
    FOR t IN
        SELECT n.nspname, c.relname
          FROM pg_class c
          JOIN pg_namespace n ON n.oid = c.relnamespace
         WHERE n.nspname = 'public'
           AND c.relkind IN ('r', 'p')
           AND NOT c.relispartition
           AND c.relname <> 'flyway_schema_history'
         ORDER BY n.nspname, c.relname
    LOOP
        EXECUTE format('SELECT count(*) FROM %I.%I', t.nspname, t.relname) INTO remaining_rows;
        table_count := table_count + 1;
        IF remaining_rows <> 0 THEN
            RAISE EXCEPTION 'Reset verification failed: %.% still has % row(s)', t.nspname, t.relname, remaining_rows;
        END IF;
    END LOOP;

    RAISE NOTICE 'Verified % application table(s) contain zero rows; Flyway history was preserved.', table_count;
END
$verify$;
COMMIT;
'@

    $result = Invoke-LocalPsql -Database $script:DatabaseName -Sql $resetSql
    if (-not [string]::IsNullOrWhiteSpace($result)) {
        Write-Host $result
    }
    Write-Host "Da xoa du lieu ung dung public trong database '$($script:DatabaseName)' tren localhost:$($script:DatabasePort). Schema, lich su Flyway va kho luu tru V24/V25 duoc giu nguyen."
}
finally {
    if ($null -eq $previousPgPassword) {
        [Environment]::SetEnvironmentVariable('PGPASSWORD', $null, 'Process')
    }
    else {
        [Environment]::SetEnvironmentVariable('PGPASSWORD', $previousPgPassword, 'Process')
    }
}
