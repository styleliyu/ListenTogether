[CmdletBinding()]
param(
  [switch]$EnsureDeviceIdOnly
)

$ErrorActionPreference = "Stop"
$envPath = Join-Path (Split-Path $PSScriptRoot -Parent) ".env"

function Read-RequiredValue([string]$Prompt) {
  do {
    $value = Read-Host $Prompt
  } while ([string]::IsNullOrWhiteSpace($value))
  return $value.Trim()
}

function Read-RequiredSecret([string]$Prompt) {
  Write-Host -NoNewline "${Prompt}: "
  $buffer = [Text.StringBuilder]::new()
  $complete = $false
  while (-not $complete) {
    $key = [Console]::ReadKey($true)
    if ($key.Key -eq [ConsoleKey]::Enter) {
      $complete = $true
    } elseif ($key.Key -eq [ConsoleKey]::Backspace) {
      if ($buffer.Length -gt 0) {
        $buffer.Length = $buffer.Length - 1
      }
    } elseif ($key.Key -eq [ConsoleKey]::C -and ($key.Modifiers -band [ConsoleModifiers]::Control)) {
      Write-Host
      throw "Configuration cancelled"
    } elseif ($key.KeyChar -ne [char]0) {
      [void]$buffer.Append($key.KeyChar)
    }
  }
  Write-Host

  $value = $buffer.ToString().Trim()
  [void]$buffer.Clear()
  if ([string]::IsNullOrWhiteSpace($value)) {
    throw "$Prompt cannot be empty"
  }
  return $value
}

function Normalize-Key([string]$Value) {
  return ($Value -replace '-----BEGIN (PUBLIC|PRIVATE) KEY-----', '' `
                 -replace '-----END (PUBLIC|PRIVATE) KEY-----', '' `
                 -replace '\s', '')
}

function Get-EnvValue([System.Collections.Generic.List[string]]$Lines, [string]$Name) {
  $prefix = "$Name="
  foreach ($line in $Lines) {
    if ($line.StartsWith($prefix, [StringComparison]::Ordinal)) {
      return $line.Substring($prefix.Length).Trim()
    }
  }
  return ""
}

function Set-EnvValue([System.Collections.Generic.List[string]]$Lines, [string]$Name, [string]$Value) {
  $prefix = "$Name="
  for ($index = 0; $index -lt $Lines.Count; $index++) {
    if ($Lines[$index].StartsWith($prefix, [StringComparison]::Ordinal)) {
      $Lines[$index] = "$prefix$Value"
      return
    }
  }
  $Lines.Add("$prefix$Value")
}

$lines = [System.Collections.Generic.List[string]]::new()
if (Test-Path -LiteralPath $envPath) {
  Get-Content -LiteralPath $envPath -Encoding UTF8 | ForEach-Object { $lines.Add($_) }
}

if ($EnsureDeviceIdOnly) {
  $deviceId = Get-EnvValue $lines "NETEASE_OPENAPI_DEVICE_ID"
  $parsedDeviceId = [guid]::Empty
  $hasValidDeviceId = -not [string]::IsNullOrWhiteSpace($deviceId) -and
    [guid]::TryParse($deviceId, [ref]$parsedDeviceId)
  if (-not $hasValidDeviceId) {
    $deviceId = [guid]::NewGuid().ToString("N")
    Set-EnvValue $lines "NETEASE_OPENAPI_DEVICE_ID" $deviceId
    Set-Content -LiteralPath $envPath -Value $lines -Encoding UTF8
    Write-Host "NetEase OpenAPI device ID generated in server/.env."
  } else {
    Write-Host "NetEase OpenAPI device ID already exists; no changes made."
  }
  exit 0
}

Write-Host "Configure NetEase OpenAPI in server/.env (values will not be printed)."
Write-Host "The official server-side signer requires AppID and PrivateKey."
$appId = Read-RequiredValue "AppID"
$privateKey = Normalize-Key (Read-RequiredSecret "PrivateKey")
$deviceId = Get-EnvValue $lines "NETEASE_OPENAPI_DEVICE_ID"
$parsedDeviceId = [guid]::Empty
$hasValidDeviceId = -not [string]::IsNullOrWhiteSpace($deviceId) -and
  [guid]::TryParse($deviceId, [ref]$parsedDeviceId)
if (-not $hasValidDeviceId) {
  $deviceId = [guid]::NewGuid().ToString("N")
}

Set-EnvValue $lines "NETEASE_OPENAPI_ENABLED" "true"
Set-EnvValue $lines "NETEASE_OPENAPI_BASE_URL" "https://openncm.music.163.com"
Set-EnvValue $lines "NETEASE_OPENAPI_TIMEOUT_MS" "8000"
Set-EnvValue $lines "NETEASE_OPENAPI_APP_ID" $appId
Set-EnvValue $lines "NETEASE_OPENAPI_PRIVATE_KEY" $privateKey
Set-EnvValue $lines "NETEASE_OPENAPI_DEVICE_ID" $deviceId

Set-Content -LiteralPath $envPath -Value $lines -Encoding UTF8
Write-Host "NetEase OpenAPI configuration saved to server/.env."
