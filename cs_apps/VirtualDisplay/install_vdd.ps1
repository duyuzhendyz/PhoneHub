# 真副屏 · 安装虚拟显示器驱动（Virtual Display Driver）
# 需要管理员权限（install_vdd.bat 会负责提权）
$ErrorActionPreference = 'Stop'

$root = Split-Path -Parent $MyInvocation.MyCommand.Path
$drvDir = Join-Path $root 'driver\VirtualDisplayDriver'
$inf    = Join-Path $drvDir 'MttVDD.inf'
$cat    = Join-Path $drvDir 'mttvdd.cat'
$nef    = Join-Path $root 'driver\nefcon\x64\nefconc.exe'
$settings = Join-Path $drvDir 'vdd_settings.xml'

Write-Host "============================================" -ForegroundColor Cyan
Write-Host " 真副屏 · 安装虚拟显示器驱动 (VDD)" -ForegroundColor Cyan
Write-Host "============================================" -ForegroundColor Cyan

foreach ($f in @($inf, $cat, $nef)) {
    if (-not (Test-Path $f)) {
        Write-Host "[错误] 缺文件: $f" -ForegroundColor Red
        exit 1
    }
}

# ---------- 1) 把驱动签名证书装进本机受信任存储 ----------
Write-Host "[1/4] 导入驱动签名证书..." -ForegroundColor Yellow
$certs = New-Object System.Security.Cryptography.X509Certificates.X509Certificate2Collection
$certs.Import([System.IO.File]::ReadAllBytes($cat))
$tmp = Join-Path $env:TEMP 'vdd_certs'
New-Item -ItemType Directory -Path $tmp -Force | Out-Null
foreach ($c in $certs) {
    # 自签根证书进 Root，叶子证书进 TrustedPublisher
    $store = if ($c.Subject -eq $c.Issuer) { 'Cert:\LocalMachine\Root' } else { 'Cert:\LocalMachine\TrustedPublisher' }
    $p = Join-Path $tmp "$($c.Thumbprint).cer"
    [System.IO.File]::WriteAllBytes($p, $c.Export([System.Security.Cryptography.X509Certificates.X509ContentType]::Cert))
    try {
        Import-Certificate -FilePath $p -CertStoreLocation $store | Out-Null
        Write-Host "      + $store  $($c.Subject)"
    } catch {
        Write-Host "      (跳过 $store : $($_.Exception.Message))" -ForegroundColor DarkYellow
    }
}

# ---------- 2) 安装驱动（创建 ROOT 枚举设备 + 装 UMDF 驱动） ----------
Write-Host "[2/4] 安装驱动（nefcon）..." -ForegroundColor Yellow
Push-Location (Join-Path $root 'driver')
& $nef install $inf 'Root\MttVDD'
$rc = $LASTEXITCODE
Pop-Location
# 3010 = ERROR_SUCCESS_REBOOT_REQUIRED，是「装成功了但要重启」，不是失败
if ($rc -ne 0 -and $rc -ne 3010) {
    Write-Host "[错误] nefcon 安装失败，返回码 $rc" -ForegroundColor Red
    exit 1
}
if ($rc -eq 3010) {
    Write-Host "      安装成功，但系统要求重启后才生效（返回码 3010）" -ForegroundColor Yellow
}

# ---------- 3) 放默认配置 ----------
Write-Host "[3/4] 写入默认配置 C:\VirtualDisplayDriver\vdd_settings.xml ..." -ForegroundColor Yellow
New-Item -ItemType Directory -Path 'C:\VirtualDisplayDriver' -Force | Out-Null
Copy-Item $settings 'C:\VirtualDisplayDriver\vdd_settings.xml' -Force

# ---------- 4) 检查 ----------
Write-Host "[4/4] 检查结果..." -ForegroundColor Yellow
Start-Sleep -Seconds 4
$found = & pnputil /enum-devices /class Display | Select-String -Pattern 'Virtual Display|MttVDD' -SimpleMatch
if ($found) {
    Write-Host "  OK 设备已出现：" -ForegroundColor Green
    $found | ForEach-Object { Write-Host "    $_" }
} else {
    Write-Host "  未在设备列表里看到（可能要等几秒，或重启一次）" -ForegroundColor DarkYellow
}

Write-Host ""
Write-Host "============================================" -ForegroundColor Green
Write-Host " 装完了。接下来（重要）：" -ForegroundColor Green
Write-Host "  1. **先重启一次**（驱动要重启才真正生效；不重启会出现物理屏被顶掉的情况）"
Write-Host "  2. 重启后桌面右键 → 显示设置 → 会多出一块显示器"
Write-Host "  3. 把「多显示器」设成「扩展这些显示器」"
Write-Host "  4. 拖一下它的位置/分辨率，让手机那块排在你想要的方位"
Write-Host "  5. 然后跑 pc\start_server.bat，手机 App 连上"
Write-Host ""
Write-Host "  出问题（物理屏没了/黑屏）：先 Win+P 选「仅电脑屏幕」，" -ForegroundColor Yellow
Write-Host "  再跑 disable_vdd.bat，或直接重启（已标记开机禁用则一定安全）。" -ForegroundColor Yellow
Write-Host "============================================" -ForegroundColor Green
