<#
.SYNOPSIS
    Rejestruje automatyczne pobieranie kopii bazy z VPS w Harmonogramie zadan Windows.

.DESCRIPTION
    Uruchamiany przez ops/vps/wlacz-automatyczne-kopie.sh (w WSL), nie recznie.
    Zadanie "CG-connector kopia z VPS" startuje 2 min po zalogowaniu i codziennie o 18:00
    (StartWhenAvailable nadrabia, gdy laptop byl wylaczony) i bez okna uruchamia w WSL
    pobierz-kopie-z-vps.sh --co-dni <Days>. Nie wymaga uprawnien administratora.
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory)][ValidatePattern('^[A-Za-z0-9._-]+\z')][string]$Distro,
    [Parameter(Mandatory)][ValidatePattern('^/[A-Za-z0-9_./-]+\z')][string]$RepoPath,
    [Parameter(Mandatory)][ValidatePattern('^[A-Za-z0-9._-]+@[A-Za-z0-9.:-]+\z')][string]$Vps,
    [ValidateRange(1, 999)][int]$Days = 7,
    [string]$TaskName = "CG-connector kopia z VPS"
)

$ErrorActionPreference = "Stop"

$script = "$RepoPath/ops/vps/pobierz-kopie-z-vps.sh"
$action = New-ScheduledTaskAction -Execute "$env:WINDIR\System32\conhost.exe" `
    -Argument "--headless `"$env:WINDIR\System32\wsl.exe`" -d $Distro --exec bash $script --co-dni $Days $Vps"

$user = "$env:USERDOMAIN\$env:USERNAME"
$atLogon = New-ScheduledTaskTrigger -AtLogOn -User $user
$atLogon.Delay = "PT2M"   # chwila na polaczenie z siecia
$daily = New-ScheduledTaskTrigger -Daily -At "18:00"

$settings = New-ScheduledTaskSettingsSet `
    -AllowStartIfOnBatteries `
    -DontStopIfGoingOnBatteries `
    -StartWhenAvailable `
    -MultipleInstances IgnoreNew `
    -ExecutionTimeLimit (New-TimeSpan -Minutes 30)
$principal = New-ScheduledTaskPrincipal -UserId $user -LogonType Interactive -RunLevel Limited

Register-ScheduledTask -TaskName $TaskName `
    -Description "Co $Days dni pobiera kopie bazy CG-connector z VPS na dysk laptopa." `
    -Action $action -Trigger @($atLogon, $daily) -Settings $settings -Principal $principal `
    -Force | Out-Null
Write-Host "Zadanie '$TaskName' zarejestrowane: nowa kopia co $Days dni."
