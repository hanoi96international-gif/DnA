# Richtet auf dem Prüfrechner eine virtuelle Tonkarte ein (VB-CABLE). Nur für die CI: Die Rechner von GitHub haben keine.
$ErrorActionPreference = 'Stop'
$dir = 'C:\ProgramData\chocolatey\lib\vb-cable\tools'
choco install vb-cable -y --no-progress --limit-output | Out-Host
Get-ChildItem $dir -Recurse -File | ForEach-Object { Write-Host "$($_.Length) $($_.FullName)" }

function Devices { @(Get-PnpDevice -Class AudioEndpoint -PresentOnly -ErrorAction SilentlyContinue | Where-Object Status -eq 'OK') }

if (-not (Devices)) {
    # Ohne Vertrauen in den Hersteller fragt Windows in einem Fenster nach, das hier niemand sieht.
    $store = [System.Security.Cryptography.X509Certificates.X509Store]::new('TrustedPublisher', 'LocalMachine')
    $store.Open('ReadWrite')
    foreach ($file in Get-ChildItem $dir -Recurse -Filter *.cat) {
        $sign = Get-AuthenticodeSignature $file.FullName
        Write-Host "$($file.Name): $($sign.Status) $($sign.SignerCertificate.Subject)"
        if ($sign.Status -eq 'Valid') { $store.Add($sign.SignerCertificate) }
    }
    $store.Close()
    $setup = Get-ChildItem $dir -Recurse -Filter 'VBCABLE_Setup_x64.exe' | Select-Object -First 1
    $p = Start-Process $setup.FullName -ArgumentList '-i', '-h' -WorkingDirectory $setup.DirectoryName -PassThru
    if (-not $p.WaitForExit(90000)) { Write-Host 'Installer hängt'; $p.Kill() } else { Write-Host "Installer: $($p.ExitCode)" }
}
Start-Service AudioEndpointBuilder, Audiosrv
for ($i = 0; $i -lt 30 -and -not (Devices); $i++) { Start-Sleep 1 }
Get-CimInstance Win32_SoundDevice | Format-Table Name, Status | Out-Host
Devices | Format-Table FriendlyName, Status, InstanceId -AutoSize | Out-Host
if (-not (Devices)) {
    pnputil /enum-drivers /class MEDIA | Out-Host
    Get-Content C:\Windows\INF\setupapi.dev.log -Tail 80 | Out-Host
    throw 'Keine Tonkarte'
}
