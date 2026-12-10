# blcDevice COM smoke test (32-bit PowerShell required)
# Read-only: creates objects, reads properties, calls CheckStatus only.
$ErrorActionPreference = 'Stop'
$ip = if ($args.Count -ge 1) { $args[0] } else { '192.168.0.75' }

function Try-Step($label, $block) {
    try {
        $r = & $block
        Write-Output ("OK   {0} = {1}" -f $label, $r)
    } catch {
        Write-Output ("FAIL {0} : {1}" -f $label, $_.Exception.Message)
    }
}

Write-Output ("Is64BitProcess = " + [Environment]::Is64BitProcess)
Write-Output ("PSVersion      = " + $PSVersionTable.PSVersion)

$progids = @('blcDevice.TPLU', 'blcDevice.TDayRe', 'blcDevice.TDanRe', 'blcDevice.TInterfaceBase')
$objs = @{}
foreach ($pid in $progids) {
    try {
        $o = New-Object -ComObject $pid
        $objs[$pid] = $o
        Write-Output ("CREATE OK    " + $pid)
    } catch {
        Write-Output ("CREATE FAIL  " + $pid + " : " + $_.Exception.Message)
    }
}

if (-not $objs.ContainsKey('blcDevice.TPLU')) {
    Write-Output 'No TPLU object, abort.'
    exit 1
}

$plu = $objs['blcDevice.TPLU']
Write-Output '--- properties (before set) ---'
foreach ($p in @('MachineName', 'CommName', 'BaudRate', 'Port', 'Host', 'Mode', 'TimeOut', 'RetryCnt', 'Count', 'MacId', 'Multithreading')) {
    Try-Step $p { $plu.$p }
}

Write-Output '--- set Host/Port/TimeOut ---'
Try-Step 'set Host' { $plu.Host = $ip; $plu.Host }
Try-Step 'set Port' { $plu.Port = 5002; $plu.Port }
Try-Step 'set TimeOut' { $plu.TimeOut = 3000; $plu.TimeOut }

Write-Output '--- read-only probes ---'
Try-Step 'CheckStatus' { $plu.CheckStatus($ip) }
Try-Step 'Ping' { $plu.Ping() }

Write-Output '--- TDayRe ---'
if ($objs.ContainsKey('blcDevice.TDayRe')) {
    $d = $objs['blcDevice.TDayRe']
    Try-Step 'TDayRe set Host' { $d.Host = $ip; $d.Host }
    Try-Step 'TDayRe Count' { $d.Count }
    Try-Step 'TDayRe Ptime' { $d.Ptime }
}

Write-Output 'DONE'
