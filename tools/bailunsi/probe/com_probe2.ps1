# blcDevice COM 第二轮探测：搞清属性赋值与 CheckStatus 的正确用法
$ErrorActionPreference = 'Continue'
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$ip = if ($args.Count -ge 1) { $args[0] } else { '192.168.0.75' }
function P($k, $v) { Write-Output ("{0}={1}" -f $k, $v) }

$p = New-Object -ComObject blcDevice.TPLU
P 'CREATE' 'ok'

Write-Output '--- Get-Member 前 40 项 ---'
try {
    $p | Get-Member | Select-Object -First 40 | ForEach-Object { Write-Output ("  MEM {0} : {1}" -f $_.Name, $_.MemberType) }
} catch { P 'GETMEMBER' ('ERR: ' + $_.Exception.Message) }

Write-Output '--- 属性读取（raw）---'
foreach ($n in @('MachineName','CommName','Port','Host','Mode','Count','MacId')) {
    try { $v = $p.$n; P ("GET_" + $n) ("<" + $v + "> type=" + $(if ($null -eq $v) { 'null' } else { $v.GetType().Name })) }
    catch { P ("GET_" + $n) ('ERR: ' + $_.Exception.Message) }
}

Write-Output '--- 属性赋值尝试（多种写法）---'
try { $p.Host = $ip; P 'PUT_Host_simple' 'ok' } catch { P 'PUT_Host_simple' ('ERR: ' + $_.Exception.Message) }
try { [void]$p.GetType().InvokeMember('Host', [System.Reflection.BindingFlags]::SetProperty, $null, $p, @($ip)); P 'PUT_Host_reflect' 'ok' } catch { P 'PUT_Host_reflect' ('ERR: ' + $_.Exception.Message) }
try { $p.Port = 5002; P 'PUT_Port' 'ok' } catch { P 'PUT_Port' ('ERR: ' + $_.Exception.Message) }
try { $p.TimeOut = 3000; P 'PUT_TimeOut' 'ok' } catch { P 'PUT_TimeOut' ('ERR: ' + $_.Exception.Message) }
try { $p.Mode = 0; P 'PUT_Mode0' 'ok' } catch { P 'PUT_Mode0' ('ERR: ' + $_.Exception.Message) }

Write-Output '--- AddDevice 后再探测 ---'
try { $p.AddDevice($ip); P 'AddDevice' 'ok' } catch { P 'AddDevice' ('ERR: ' + $_.Exception.Message) }
try { P 'CheckStatus_after_add' ($p.CheckStatus($ip)) } catch { P 'CheckStatus_after_add' ('ERR: ' + $_.Exception.Message) }
try { P 'Ping_after_add' ($p.Ping()) } catch { P 'Ping_after_add' ('ERR: ' + $_.Exception.Message) }

Write-Output '--- Read 试探 ---'
try { P 'Read0' ($p.Read(0)) } catch { P 'Read0' ('ERR: ' + $_.Exception.Message) }
try { P 'Count_after_Read0' ($p.Count) } catch { }
try { P 'Read1' ($p.Read(1)) } catch { P 'Read1' ('ERR: ' + $_.Exception.Message) }
try { P 'Count_after_Read1' ($p.Count) } catch { }

Write-Output '--- 其他接口空转测试 ---'
foreach ($pid in @('blcDevice.TInterfaceBase','blcDevice.TDayRe','blcDevice.TDanRe','blcDevice.TConfig')) {
    try {
        $o = New-Object -ComObject $pid
        $c = $null
        try { $c = $o.Count } catch { }
        P ("OBJ_" + $pid) ("ok count=" + $c)
    } catch { P ("OBJ_" + $pid) ('ERR: ' + $_.Exception.Message) }
}

exit 0
