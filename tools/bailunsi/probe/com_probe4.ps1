# blcDevice COM 第四轮：验证 AddDevice 是否能初始化连接上下文（Host/Port 可用）
# 只读；不调用 Write()
$ErrorActionPreference = 'Continue'
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$ip = if ($args.Count -ge 1) { $args[0] } else { '192.168.0.75' }
function P($k, $v) { Write-Output ("{0}={1}" -f $k, $v) }
function TrySet($obj, $name, $val) {
    try { $obj.$name = $val; P ("SET_" + $name + "_" + $val) 'OK' }
    catch { P ("SET_" + $name + "_" + $val) ('ERR: ' + $_.Exception.Message) }
}

foreach ($fmt in @($ip, "$ip:5002", "$ip,5002", "192.168.0.75")) {
    Write-Output ("=== AddDevice('" + $fmt + "') ===")
    try {
        $p = New-Object -ComObject blcDevice.TPLU
        $p.AddDevice($fmt)
        P 'AddDevice' 'ok'
        try { P 'Count_after_AddDevice' $p.Count } catch { P 'Count_after_AddDevice' 'ERR' }
        # AddDevice 之后重新尝试连接类属性
        TrySet $p 'Host' $ip
        TrySet $p 'Port' 5002
        TrySet $p 'Mode' 1
        TrySet $p 'TimeOut' 3000
        TrySet $p 'RetryCnt' 1
        try { P 'GET_Host' ("<" + $p.Host + ">") } catch { }
        try { P 'GET_Port' ("<" + $p.Port + ">") } catch { }
        try { P 'GET_Mode' ("<" + $p.Mode + ">") } catch { }
        try { P 'GET_Connected' ("<" + $p.Connected + ">") } catch { }
        try { P 'CheckStatus' ($p.CheckStatus($ip)) } catch { P 'CheckStatus' ('ERR: ' + $_.Exception.Message) }
        try { P 'Ping' ($p.Ping()) } catch { P 'Ping' ('ERR: ' + $_.Exception.Message) }
        try { P 'Read0' ($p.Read(0)) } catch { P 'Read0' ('ERR: ' + $_.Exception.Message) }
        try { P 'Count_after_Read0' $p.Count } catch { }
        [void][System.Runtime.InteropServices.Marshal]::ReleaseComObject($p)
    } catch { P 'PHASE' ('ERR: ' + $_.Exception.Message) }
}

Write-Output '=== 尝试：先设 CommName(串口) 触发设备对象创建 ==='
try {
    $q = New-Object -ComObject blcDevice.TPLU
    TrySet $q 'CommName' 'COM1'
    TrySet $q 'BaudRate' 9600
    TrySet $q 'Host' $ip
    TrySet $q 'Port' 5002
} catch { P 'COMM' ('ERR: ' + $_.Exception.Message) }

Write-Output '=== TDayRe 试点（它的 Clear 是成功的）==='
try {
    $d = New-Object -ComObject blcDevice.TDayRe
    $d.AddDevice($ip)
    TrySet $d 'Host' $ip
    TrySet $d 'Port' 5002
    try { P 'D_Read0' ($d.Read(0)) } catch { P 'D_Read0' ('ERR: ' + $_.Exception.Message) }
    try { P 'D_Count' $d.Count } catch { }
} catch { P 'DAYRE' ('ERR: ' + $_.Exception.Message) }

Write-Output 'END'
exit 0
