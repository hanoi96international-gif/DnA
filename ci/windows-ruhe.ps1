# Macht den Prüfrechner still, bevor Bild und Ton gemessen werden. Nur für die CI, nichts davon gelangt in die App.
#
# Der Bildschirm dieser Rechner hat keinen Bildwechsel. Windows setzt ihn je Takt nur einmal zusammen: Weckte ein anderes Programm es kurz vorher, kommt das Bild der App
# erst einen Takt später dran. Mitschrift 53195985430: die Uhr der Taskleiste. Mitschrift 53201995250: Startmenü und Suche, 5,5 ms vor dem Bild, obwohl beide niemand
# geöffnet hatte. Dazu kommt die Wartung von Windows, die im selben Lauf bis 3,2 s Rechenzeit verbrauchte.
#
# Die App kann das nicht verhindern, und auf einem Bildschirm mit eigenem Bildwechsel setzt Windows ohnehin bei jedem zusammen.
$ErrorActionPreference = 'Stop'

# Die Wartung: Updates, Datensammlung, Suchindex.
foreach ($name in 'wuauserv', 'UsoSvc', 'BITS', 'DoSvc', 'DiagTrack', 'WSearch', 'SysMain', 'TrustedInstaller') {
    $service = Get-Service $name -ErrorAction SilentlyContinue
    if (-not $service) { continue }
    try {
        Set-Service $name -StartupType Disabled
        Stop-Service $name -Force -NoWait
        Write-Host "Dienst aus: $name"
    } catch { Write-Host "Dienst bleibt: $name ($($_.Exception.Message))" }
}
foreach ($path in 'Application Experience', 'Customer Experience Improvement Program', 'UpdateOrchestrator', 'WindowsUpdate', 'Servicing', 'Windows Defender', 'Defrag', 'Diagnosis', 'DiskDiagnostic', '.NET Framework') {
    Get-ScheduledTask -TaskPath "\Microsoft\Windows\$path\*" -ErrorAction SilentlyContinue | ForEach-Object {
        try { $_ | Stop-ScheduledTask; $_ | Disable-ScheduledTask | Out-Null } catch { Write-Host "Aufgabe bleibt: $($_.Exception.Message)" }
    }
}
Get-Process CompatTelRunner, TiWorker, MoUsoCoreWorker -ErrorAction SilentlyContinue | Stop-Process -Force -ErrorAction SilentlyContinue

# Taskleiste, Startmenü und Suche. Ohne den Eintrag startet Windows die Taskleiste sofort neu.
Set-ItemProperty 'HKLM:\SOFTWARE\Microsoft\Windows NT\CurrentVersion\Winlogon' AutoRestartShell 0 -Type DWord
$shell = 'explorer', 'StartMenuExperienceHost', 'SearchHost', 'SearchApp', 'ShellExperienceHost', 'TextInputHost', 'Widgets', 'WidgetService', 'SystemSettings'
for ($i = 0; $i -lt 10; $i++) {
    $left = @(Get-Process $shell -ErrorAction SilentlyContinue)
    if (-not $left) { break }
    Write-Host "Beende: $(($left | ForEach-Object { "$($_.Name) ($($_.Id))" }) -join ', ')"
    $left | Stop-Process -Force -ErrorAction SilentlyContinue
    Start-Sleep 2
}
$left = @(Get-Process $shell -ErrorAction SilentlyContinue)
if ($left) { throw "Läuft noch: $(($left | ForEach-Object Name) -join ', ')" }
Write-Host 'Noch mit Fenster:'
Get-Process | Where-Object MainWindowHandle -ne 0 | Format-Table Name, Id, MainWindowTitle -AutoSize | Out-Host
