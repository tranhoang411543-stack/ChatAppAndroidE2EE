[CmdletBinding()]
param(
    [ValidateRange(1, 65535)]
    [int]$BackendPort = 8080,

    [string]$DeviceModel = 'SM-A366B',

    [string]$DeviceSerial
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

function Get-AndroidSdkRoot {
    $candidates = @()

    if (-not [string]::IsNullOrWhiteSpace($env:ANDROID_SDK_ROOT)) {
        $candidates += $env:ANDROID_SDK_ROOT
    }
    if (-not [string]::IsNullOrWhiteSpace($env:ANDROID_HOME)) {
        $candidates += $env:ANDROID_HOME
    }

    $localPropertiesPath = Join-Path $PSScriptRoot 'local.properties'
    if (Test-Path -LiteralPath $localPropertiesPath) {
        $sdkLine = Get-Content -LiteralPath $localPropertiesPath |
            Where-Object { $_ -match '^\s*sdk\.dir\s*=' } |
            Select-Object -First 1

        if ($sdkLine -match '^\s*sdk\.dir\s*=\s*(.*)$') {
            # local.properties uses Java-properties escaping, for example C\:\\Android\\Sdk.
            $localSdk = $Matches[1].Trim().Replace('\\', '\').Replace('\:', ':')
            if (-not [string]::IsNullOrWhiteSpace($localSdk)) {
                $candidates += $localSdk
            }
        }
    }

    if (-not [string]::IsNullOrWhiteSpace($env:LOCALAPPDATA)) {
        $candidates += (Join-Path $env:LOCALAPPDATA 'Android\Sdk')
    }

    foreach ($candidate in $candidates) {
        $expandedCandidate = [Environment]::ExpandEnvironmentVariables($candidate.Trim().Trim('"'))
        if (Test-Path -LiteralPath $expandedCandidate -PathType Container) {
            return [System.IO.Path]::GetFullPath($expandedCandidate)
        }
    }

    return $null
}

function Invoke-CheckedAdb {
    param(
        [Parameter(Mandatory = $true)]
        [string[]]$Arguments,

        [Parameter(Mandatory = $true)]
        [string]$Purpose
    )

    # Windows PowerShell 5.1 can turn native stderr into a terminating error
    # when ErrorActionPreference is Stop, even if the process succeeds.
    $previousErrorActionPreference = $ErrorActionPreference
    try {
        $ErrorActionPreference = 'Continue'
        $output = @(& $script:AdbPath @Arguments 2>&1)
        $exitCode = $LASTEXITCODE
    }
    finally {
        $ErrorActionPreference = $previousErrorActionPreference
    }
    if ($exitCode -ne 0) {
        $details = ($output | ForEach-Object { [string]$_ }) -join [Environment]::NewLine
        throw "ADB không thể $Purpose (mã thoát $exitCode).`n$details"
    }

    return $output
}

function Test-LocalBackendPort {
    param([int]$Port)

    $client = New-Object System.Net.Sockets.TcpClient
    try {
        $connection = $client.BeginConnect('127.0.0.1', $Port, $null, $null)
        if (-not $connection.AsyncWaitHandle.WaitOne(1500)) {
            return $false
        }

        $client.EndConnect($connection)
        return $true
    }
    catch {
        return $false
    }
    finally {
        $client.Close()
    }
}

function Test-IsUsbAdbSerial {
    param([string]$Serial)

    if ($Serial -like 'emulator-*') { return $false }
    if ($Serial -match '\._adb-tls-connect') { return $false }
    if ($Serial -match ':') { return $false }
    return $true
}

function Test-ApkPackage {
    param([string]$Path)

    $archive = $null
    try {
        Add-Type -AssemblyName System.IO.Compression.FileSystem
        $archive = [System.IO.Compression.ZipFile]::OpenRead($Path)
        foreach ($entryName in @('AndroidManifest.xml', 'resources.arsc')) {
            $entry = $archive.GetEntry($entryName)
            if ($null -eq $entry -or $entry.Length -eq 0) {
                return $false
            }
        }
        return $true
    }
    catch {
        return $false
    }
    finally {
        if ($null -ne $archive) {
            $archive.Dispose()
        }
    }
}

function Invoke-GradleBuildWithResourceRetry {
    param(
        [Parameter(Mandatory = $true)]
        [string]$WrapperPath,

        [Parameter(Mandatory = $true)]
        [string[]]$GradleArguments
    )

    for ($attempt = 1; $attempt -le 2; $attempt++) {
        $result = @{ RJarDeleteFailed = $false }
        $previousErrorActionPreference = $ErrorActionPreference
        try {
            # Native stderr can contain blank ErrorRecords in Windows PowerShell 5.1.
            $ErrorActionPreference = 'Continue'
            & $WrapperPath @GradleArguments 2>&1 | ForEach-Object {
                $line = if ($_ -is [System.Management.Automation.ErrorRecord]) {
                    $_.Exception.Message
                }
                else {
                    [string]$_
                }
                if ($line -match '(?i)couldn.t delete\s+.*[\\/]R\.jar(?:\s|$)') {
                    $result.RJarDeleteFailed = $true
                }
                Write-Host $line
            }
            $exitCode = $LASTEXITCODE
        }
        finally {
            $ErrorActionPreference = $previousErrorActionPreference
        }

        if ($exitCode -eq 0 -or -not $result.RJarDeleteFailed -or $attempt -eq 2) {
            return [pscustomobject]@{
                ExitCode = $exitCode
                RJarDeleteFailed = $result.RJarDeleteFailed
            }
        }

        Write-Warning 'Gradle chưa xóa được R.jar. Chờ 3 giây rồi thử build lại một lần.'
        Start-Sleep -Seconds 3
    }
}

$sdkRoot = Get-AndroidSdkRoot
$adbCandidate = if ($sdkRoot) { Join-Path $sdkRoot 'platform-tools\adb.exe' } else { $null }

if ($adbCandidate -and (Test-Path -LiteralPath $adbCandidate -PathType Leaf)) {
    $script:AdbPath = $adbCandidate
}
else {
    $adbCommand = Get-Command 'adb.exe' -ErrorAction SilentlyContinue
    if (-not $adbCommand) {
        $adbCommand = Get-Command 'adb' -ErrorAction SilentlyContinue
    }
    if (-not $adbCommand) {
        throw 'Không tìm thấy adb.exe. Hãy kiểm tra Android SDK trong local.properties hoặc biến ANDROID_SDK_ROOT.'
    }
    $script:AdbPath = $adbCommand.Source
}

$gradleWrapper = Join-Path $PSScriptRoot 'gradlew.bat'
if (-not (Test-Path -LiteralPath $gradleWrapper -PathType Leaf)) {
    throw "Không tìm thấy Gradle wrapper: $gradleWrapper"
}

$apiBaseUrl = "http://127.0.0.1:$BackendPort/"
$apkPath = Join-Path $PSScriptRoot 'app\build\outputs\apk\debug\app-debug.apk'

Write-Host 'Khởi động ADB và dò điện thoại Android đang kết nối qua USB...'
$null = Invoke-CheckedAdb -Arguments @('start-server') -Purpose 'khởi động máy chủ'
$deviceOutput = @(Invoke-CheckedAdb -Arguments @('devices', '-l') -Purpose 'liệt kê thiết bị')

$usbDevices = @()
foreach ($line in $deviceOutput) {
    $textLine = [string]$line
    if ($textLine -match '^\s*(\S+)\s+(device|offline|unauthorized)(?:\s|$)') {
        $serial = $Matches[1]
        $state = $Matches[2]
        if ($state -ne 'device' -or -not (Test-IsUsbAdbSerial -Serial $serial)) {
            continue
        }

        $modelOutput = @(Invoke-CheckedAdb -Arguments @('-s', $serial, 'shell', 'getprop', 'ro.product.model') -Purpose "đọc mẫu thiết bị $serial")
        $modelName = (($modelOutput | ForEach-Object { [string]$_ }) -join '').Trim()
        $usbDevices += [pscustomobject]@{
            Serial = $serial
            Model  = $modelName
        }
    }
}

if (-not [string]::IsNullOrWhiteSpace($DeviceSerial)) {
    $targetDevice = $usbDevices | Where-Object { $_.Serial -eq $DeviceSerial } | Select-Object -First 1
    if (-not $targetDevice) {
        throw "Không thấy thiết bị USB đang ở trạng thái sẵn sàng với serial '$DeviceSerial'. Mở khóa điện thoại và chấp nhận lời nhắc USB debugging."
    }
    if ($targetDevice.Model -notmatch "^$([regex]::Escape($DeviceModel))(?:/.*)?$") {
        throw "Thiết bị '$DeviceSerial' là '$($targetDevice.Model)', không khớp mẫu yêu cầu '$DeviceModel'."
    }
}
else {
    $matchingDevices = @($usbDevices | Where-Object { $_.Model -match "^$([regex]::Escape($DeviceModel))(?:/.*)?$" })
    if ($matchingDevices.Count -eq 0) {
        $found = if ($usbDevices.Count -gt 0) {
            ($usbDevices | ForEach-Object { "$($_.Model) [$($_.Serial)]" }) -join ', '
        }
        else {
            'không có thiết bị USB nào ở trạng thái sẵn sàng'
        }
        throw "Không tìm thấy điện thoại '$DeviceModel'. Thiết bị đang thấy: $found. Kiểm tra dây USB, bật USB debugging và chấp nhận lời nhắc trên điện thoại."
    }
    if ($matchingDevices.Count -gt 1) {
        $matchesText = ($matchingDevices | ForEach-Object { "$($_.Model) [$($_.Serial)]" }) -join ', '
        throw "Có nhiều điện thoại '$DeviceModel' đang kết nối: $matchesText. Chạy lại với -DeviceSerial <serial> để chọn đúng máy."
    }
    $targetDevice = $matchingDevices[0]
}

$serial = $targetDevice.Serial
Write-Host "Đã chọn $($targetDevice.Model) (serial $serial)."

if (Test-LocalBackendPort -Port $BackendPort) {
    Write-Host "Backend đang lắng nghe trên 127.0.0.1:$BackendPort."
}
else {
    Write-Warning "Chưa phát hiện backend trên 127.0.0.1:$BackendPort. Script vẫn cài ứng dụng và tạo adb reverse; hãy khởi động backend ở cổng này trước khi dùng các chức năng mạng."
}

Write-Host "Đang build APK debug với API URL $apiBaseUrl ..."
Push-Location $PSScriptRoot
try {
    $gradleResult = Invoke-GradleBuildWithResourceRetry -WrapperPath $gradleWrapper -GradleArguments @(
        '--no-daemon', ':app:assembleDebug', "-PchatappDebugApiBaseUrl=$apiBaseUrl"
    )
}
finally {
    Pop-Location
}

if ($gradleResult.ExitCode -ne 0) {
    if ($gradleResult.RJarDeleteFailed) {
        throw 'Gradle vẫn không xóa được R.jar sau khi thử lại. Hãy kiểm tra tiến trình đang build hoặc quyền truy cập tệp rồi chạy lại script.'
    }
    throw "Gradle build thất bại (mã thoát $($gradleResult.ExitCode)). Xem lỗi phía trên rồi chạy lại script."
}
if (-not (Test-Path -LiteralPath $apkPath -PathType Leaf)) {
    throw "Gradle kết thúc nhưng không tìm thấy APK tại $apkPath"
}
if (-not (Test-ApkPackage -Path $apkPath)) {
    Write-Warning 'APK được tạo chưa đầy đủ. Đang build lại một lần trước khi cài.'
    Push-Location $PSScriptRoot
    try {
        $gradleResult = Invoke-GradleBuildWithResourceRetry -WrapperPath $gradleWrapper -GradleArguments @(
            '--no-daemon', '--rerun-tasks', ':app:assembleDebug', "-PchatappDebugApiBaseUrl=$apiBaseUrl"
        )
    }
    finally {
        Pop-Location
    }
    if ($gradleResult.ExitCode -ne 0 -or -not (Test-ApkPackage -Path $apkPath)) {
        throw 'APK vẫn chưa đầy đủ sau khi build lại. Hãy chờ các lần build khác kết thúc rồi chạy lại script.'
    }
}

Write-Host "Đang tạo adb reverse tcp:$BackendPort -> tcp:$BackendPort trên điện thoại..."
$null = Invoke-CheckedAdb -Arguments @('-s', $serial, 'reverse', "tcp:$BackendPort", "tcp:$BackendPort") -Purpose 'tạo đường adb reverse'
$reverseOutput = @(Invoke-CheckedAdb -Arguments @('-s', $serial, 'reverse', '--list') -Purpose 'kiểm tra đường adb reverse')
$reverseText = ($reverseOutput | ForEach-Object { [string]$_ }) -join [Environment]::NewLine
$escapedPort = [regex]::Escape("tcp:$BackendPort")
if ($reverseText -notmatch "$escapedPort\s+$escapedPort") {
    throw "ADB không xác nhận được đường reverse tcp:$BackendPort. Kết quả: $reverseText"
}

Write-Host "Đang cài APK (giữ dữ liệu ứng dụng hiện có): $apkPath"
$installOutput = @(Invoke-CheckedAdb -Arguments @('-s', $serial, 'install', '-r', $apkPath) -Purpose 'cài APK')
$installOutput | ForEach-Object { Write-Host ([string]$_) }

Write-Host ''
Write-Host 'Hoàn tất.'
Write-Host "Thiết bị: $($targetDevice.Model) [$serial]"
Write-Host "API trong APK: $apiBaseUrl"
Write-Host "ADB reverse: tcp:$BackendPort trên điện thoại -> tcp:$BackendPort trên máy tính"
Write-Host 'Nếu rút cáp, khởi động lại ADB hoặc khởi động lại điện thoại, hãy chạy lại script để tạo lại adb reverse.'
