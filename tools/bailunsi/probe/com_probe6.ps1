# blcDevice COM 第六轮：正确顺序 = AddDevice -> 配 Mode/Port -> 探测
# 用法: com_probe6.ps1 <ip> <mode>
# 只读；不调用 Write()
$ErrorActionPreference = 'Continue'
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$ip = if ($args.Count -ge 1) { $args[0] } else { '192.168.0.75' }
$mode = if ($args.Count -ge 2) { [int]$args[1] } else { 1 }
function P($k, $v) { Write-Output ("{0}={1}" -f $k, $v) }
function Timed($label, $block) {
    $sw = [System.Diagnostics.Stopwatch]::StartNew()
    try { $r = & $block; P $label ("{0} (ms={1})" -f $r, $sw.ElapsedMilliseconds) }
    catch { P $label ("ERR: {0} (ms={1})" -f $_.Exception.Message, $sw.ElapsedMilliseconds) }
}

P 'IP' $ip
P 'MODE_TRY' $mode

$p = New-Object -ComObject blcDevice.TPLU

# 步骤 1：AddDevice 建立设备上下文
Timed 'AddDevice' { $p.AddDevice($ip) }
try { P 'MacId_after' ("<" + $p.MacId + ">") } catch { }
try { P 'Count_after' $p.Count } catch { }

# 步骤 2：配置连接参数（必须 AddDevice 之后）
Timed 'SET_Mode' { $p.Mode = $mode }
Timed 'SET_Port' { $p.Port = 5002 }
Timed 'SET_TimeOut' { $p.TimeOut = 5000 }
Timed 'SET_RetryCnt' { $p.RetryCnt = 2 }
try { P 'GET_Mode' $p.Mode } catch { }
try { P 'GET_Port' $p.Port } catch { }
try { P 'GET_TimeOut' $p.TimeOut } catch { }

# 步骤 3：探测
try { P 'Connected' $p.Connected } catch { }
Timed 'CheckStatus' { $p.CheckStatus($ip) }
Timed 'Ping' { $p.Ping() }
Timed 'Read0' { $p.Read(0) }
try { P 'Count_after_Read0' $p.Count } catch { }
Timed 'Read1' { $p.Read(1) }
try { P 'Count_after_Read1' $p.Count } catch { }
try { P 'MachineName' ("<" + $p.MachineName + ">") } catch { }

Write-Output 'END'
# COM 释放会挂起，直接强退
[Environment]::Exit(0)
