param([Parameter(Mandatory = $true)][string]$UpstreamDirectory)

$ErrorActionPreference = 'Stop'
$upstream = Join-Path (Resolve-Path -LiteralPath $UpstreamDirectory).Path 'natives/src/main/jniLibs'
$appRoot = Join-Path (Split-Path -Parent $PSScriptRoot) 'app/src/main/jniLibs'
$hashes = @{
    'arm64-v8a/libpython.so' = '3BB14754D30D7BA58B2AB90D7B39799371CF308C493EFD80C0F20A105698E055'
    'arm64-v8a/libqjs-cli.so' = 'DEB12E616F70BE291516C54AE5A174D40389047EF7B5BCCCFC5CB304D2D65B8D'
    'arm64-v8a/libpython.tar.xz.so' = '40443D45366A74414138D1269E080C3F56886558D3CC8BB934A1F6A49398B853'
    'armeabi-v7a/libpython.so' = 'DEBE8609D0E02C57F6C7EC2974F28BD2D5346F58610AFBA3B70296451992383E'
    'armeabi-v7a/libqjs-cli.so' = '9FECDCEB73711DAD4E0851D337DB84765F78D0E1622BFF76DB7800B5848C597F'
    'armeabi-v7a/libpython.tar.xz.so' = 'A2A54758E9C0482972E44F343371E46147BC6D8458F0B64CABE6CDECADA71E2E'
}

foreach ($file in $hashes.Keys) {
    if ((Get-FileHash -LiteralPath (Join-Path $upstream $file)).Hash -ne $hashes[$file]) {
        throw "Unexpected upstream payload: $file"
    }
}

foreach ($abi in 'arm64-v8a', 'armeabi-v7a') {
    $src = Join-Path $upstream $abi
    $dest = New-Item -ItemType Directory -Force (Join-Path $appRoot $abi)
    $archive = Join-Path $dest 'libpython.tar.xz.so'
    $staging = "$archive.new"
    $arguments = @('-cJf', $staging, '--exclude', '*/curl_cffi', '--exclude', '*/curl_cffi-*',
        '--exclude', '*/curl_cffi.libs', '--exclude', '*/cffi', '--exclude', '*/cffi-*',
        '--exclude', '*/cffi.libs', '--exclude', '*/_cffi_backend*', ('@' + (Join-Path $src 'libpython.tar.xz.so')))
    & tar @arguments
    if ($LASTEXITCODE -ne 0) { throw "Cannot repack Python payload for $abi" }

    $entries = @(& tar -tf $staging)
    if ($LASTEXITCODE -or 'usr/lib/python3.14/site-packages/certifi/cacert.pem' -notin $entries -or
        ($entries -match '(?:^|/)(?:curl_cffi|cffi|_cffi_backend)(?:[/.-]|$)')) {
        throw "Unexpected entries in Python payload for $abi"
    }

    Copy-Item -LiteralPath (Join-Path $src 'libpython.so'), (Join-Path $src 'libqjs-cli.so') -Destination $dest.FullName
    Move-Item -LiteralPath $staging -Destination $archive -Force
}
