# blcDevice COM 第五轮：先配置 Mode/Port/TimeOut，再 AddDevice 触发连接
# 用法: com_probe5.ps1 <ip> <mode>
# 只读；不调用 Write()
$ErrorActionPreference = 'Continue'
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$ip = if ($args.Count -ge 1) { $args[0] } else { '192.168.0.75' }
$mode = if ($args.Count -ge 2) { [int]$args[1] } else { 2 }
function P($k, $v) { Write-Output ("{0}={1}" -f $k, $v) }

P 'IP' $ip
P 'MODE_TRY' $mode

$p = New-Object -ComObject blcDevice.TPLU
# 先配置，后 AddDevice
foreach ($pair in @(@('Mode', $mode), @('Port', 5002), @('TimeOut', 3000), @('RetryCnt', 1))) {
    try { $p.($pair[0]) = $pair[1]; P ("SET_" + $pair[0]) 'OK' }
    catch { P ("SET_" + $pair[0]) ('ERR: ' + $_.Exception.Message) }
}
P 'GET_Mode' $p.Mode
P 'GET_Port' $p.Port

$sw = [System.Diagnostics.Stopwatch]::StartNew()
try { $p.AddDevice($ip); P 'AddDevice' ('ok elapsed_ms=' + $sw.ElapsedMilliseconds) }
catch { P 'AddDevice' ('ERR: ' + $_.Exception.Message + ' elapsed_ms=' + $sw.ElapsedMilliseconds) }

try { P 'Connected' $p.Connected } catch { P 'Connected' 'ERR' }
try { P 'MachineName' ("<" + $p.MachineName + ">") } catch { }
try { P 'MacId' ("<" + $p.MacId + ">") } catch { }

$sw2 = [System.Diagnostics.Stopwatch]::StartNew()
try { P 'CheckStatus' ($p.CheckStatus($ip)) } catch { P 'CheckStatus' ('ERR: ' + $_.Exception.Message) }
P 'CheckStatus_elapsed_ms' $sw2.ElapsedMilliseconds

$sw3 = [System.Diagnostics.Stopwatch]::StartNew()
try { P 'Read0' ($p.Read(0)) } catch { P 'Read0' ('ERR: ' + $_.Exception.Message) }
P 'Read0_elapsed_ms' $sw3.ElapsedMilliseconds
try { P 'Count' $p.Count } catch { }

Write-Output 'END'
exit 0
