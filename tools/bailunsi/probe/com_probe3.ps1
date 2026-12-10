# blcDevice COM 第三轮探测：定位“属性全 null + put 报 E_UNEXPECTED”的根因
# 只读/无副作用；不调用 Write()
$ErrorActionPreference = 'Continue'
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
function P($k, $v) { Write-Output ("{0}={1}" -f $k, $v) }

P 'Is64Bit' ([Environment]::Is64BitProcess)
P 'ApartmentState' ([System.Threading.Thread]::CurrentThread.GetApartmentState())

Write-Output '--- 1) 集合机制是否工作：Add 后 Count 是否变化 ---'
try {
    $p = New-Object -ComObject blcDevice.TPLU
    P 'CREATE' 'ok'
    P 'Count_initial' $p.Count
    $p.Clear()
    P 'Count_after_Clear' $p.Count
    $p.Add()
    P 'Count_after_Add1' $p.Count
    $p.Add()
    P 'Count_after_Add2' $p.Count
    # Add 之后设置字段，看是否还报错
    try { $p.code = '5901'; P 'SET_code_after_Add' $p.code } catch { P 'SET_code_after_Add' ('ERR: ' + $_.Exception.Message) }
    try { $p.name1 = 'ProbeItem'; P 'SET_name1_after_Add' $p.name1 } catch { P 'SET_name1_after_Add' ('ERR: ' + $_.Exception.Message) }
    try { $p.price = 1.23; P 'SET_price_after_Add' $p.price } catch { P 'SET_price_after_Add' ('ERR: ' + $_.Exception.Message) }
} catch { P 'PHASE1' ('ERR: ' + $_.Exception.Message) }

Write-Output '--- 2) 连接相关属性（Add 之后）---'
try { $p.Host = '192.168.0.75'; P 'SET_Host' 'ok' } catch { P 'SET_Host' ('ERR: ' + $_.Exception.Message) }
try { $p.Port = 5002; P 'SET_Port' 'ok' } catch { P 'SET_Port' ('ERR: ' + $_.Exception.Message) }
try { $p.Mode = 1; P 'SET_Mode' 'ok' } catch { P 'SET_Mode' ('ERR: ' + $_.Exception.Message) }
try { $p.TimeOut = 3000; P 'SET_TimeOut' 'ok' } catch { P 'SET_TimeOut' ('ERR: ' + $_.Exception.Message) }
try { P 'GET_Host' $p.Host } catch { }
try { P 'GET_Port' $p.Port } catch { }
try { P 'GET_Mode' $p.Mode } catch { }

Write-Output '--- 3) 其他类是否同样症状 ---'
foreach ($progid in @('blcDevice.TInterfaceBase', 'blcDevice.TDayRe', 'blcDevice.TConfig', 'blcDevice.TXcLabel')) {
    try {
        $o = New-Object -ComObject $progid
        $cnt = $null
        try { $cnt = $o.Count } catch { $cnt = 'err' }
        try { $o.Clear(); P ("CLEAR_" + $progid) 'ok' } catch { P ("CLEAR_" + $progid) ('ERR: ' + $_.Exception.Message) }
        P ("OBJ_" + $progid) ("ok count=$cnt")
    } catch { P ("OBJ_" + $progid) ('ERR: ' + $_.Exception.Message) }
}

Write-Output '--- 4) 早绑定：从注册表取 CLSID 直接 CreateInstance ---'
try {
    $clsid = [Guid]'14253C87-C416-4E8E-82A7-2B8A052DFD2C'
    $t = [Type]::GetTypeFromCLSID($clsid)
    P 'CLSID_TYPE' $t.FullName
    $o2 = [Activator]::CreateInstance($t)
    P 'CLSID_CREATE' 'ok'
    try { P 'CLSID_Host' $o2.Host } catch { P 'CLSID_Host' ('ERR: ' + $_.Exception.Message) }
    try { $o2.Host = '192.168.0.75'; P 'CLSID_SET_Host' 'ok' } catch { P 'CLSID_SET_Host' ('ERR: ' + $_.Exception.Message) }
} catch { P 'CLSID' ('ERR: ' + $_.Exception.Message) }

Write-Output 'END'
exit 0
