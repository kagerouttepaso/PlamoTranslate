<#
.SYNOPSIS
  画面翻訳の評価を端末で回し、結果をPCへ取り出して採点する（docs/設計/画面翻訳.md「評価」）。

.DESCRIPTION
  1. tools/testdata/ocr/<Set>/ の画像を端末のアプリ領域 bench/in へ送る（前回分は消して入れ直す）
  2. デバッグビルドの BenchActivity を起動し、完了をlogcatで待つ
  3. bench/out を tools/testdata/ocr/<Set>-out/<Label>/ へ取り出す
  4. truth.json があれば tools/eval-screen.py で採点する

  画像と結果は著作物を含むためGitに入れない（.gitignore の /tools/testdata/ocr/）。

.EXAMPLE
  ./tools/run-bench.ps1 -Set 2026-11-05 -Label baseline
#>
param(
    [string]$Set = "2026-11-05",
    [string]$Label = (Get-Date -Format "HHmmss"),
    # 原文の言語。言語コード（auto・zh-hans・zh-hant・ko・en・fr など）で、フローティングボタンの長押しで選ぶのと同じ
    [string]$Lang = "auto",
    [switch]$Camera
)

$ErrorActionPreference = "Stop"
# adb は UTF-8 で出力する。Windows の既定が Shift_JIS でも完了行を検出する。
[Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false)
$repo = Split-Path $PSScriptRoot -Parent
$adb = Join-Path $env:LOCALAPPDATA "Android\Sdk\platform-tools\adb.exe"
$src = Join-Path $repo "tools\testdata\ocr\$Set"
$out = Join-Path $repo "tools\testdata\ocr\$Set-out\$Label"
$remote = "/sdcard/Android/data/app.plamotranslate/files/bench"

$images = @(Get-ChildItem $src -File | Where-Object { $_.Extension -match '^\.(jpg|jpeg|png)$' })
if (!$images.Count) { throw "評価画像がありません $src" }
& $adb shell "rm -rf $remote/in $remote/out; mkdir -p $remote/in" | Out-Null
$images | ForEach-Object {
    & $adb push $_.FullName "$remote/in/" | Out-Null
}
# REDMAGICは既定で全ログを止めているので、アプリのタグだけ開ける（再起動で戻る）
& $adb shell setprop log.tag.PlamoTranslate V
$mode = $Camera.IsPresent.ToString().ToLowerInvariant()
& $adb shell am start -S -W -n app.plamotranslate/.BenchActivity --es lang $Lang --ez camera $mode | Out-Null
# 端末のログを消さず、起動したプロセスだけを読む。
$appPid = & $adb shell pidof -s app.plamotranslate
if (!$appPid) { throw "評価アプリを起動できませんでした" }

$deadline = (Get-Date).AddMinutes(15)
do {
    Start-Sleep 3
    $lines = & $adb logcat -d "--pid=$appPid" -s PlamoTranslate:D
    $done = $lines | Select-String 'ベンチ: 完了'
    if (!$done -and ((& $adb shell pidof -s app.plamotranslate) -ne $appPid -or
            ($lines | Select-String 'ベンチ: (画像がありません|翻訳モデル|原文の言語を読めません)'))) {
        throw "評価アプリが完了前に停止しました"
    }
} until ($done -or (Get-Date) -gt $deadline)
if (!$done) { throw "評価の時間切れ" }
$lines | Select-String 'ベンチ:' | ForEach-Object { $_.Line -replace '^.*PlamoTranslate: ', '' }

New-Item -ItemType Directory -Force $out | Out-Null
& $adb pull "$remote/out/." $out | Out-Null
$truth = Join-Path $src "truth.json"
if (!$Camera -and (Test-Path $truth)) {
    $env:PYTHONUTF8 = "1"
    & python (Join-Path $repo "tools\eval-screen.py") (Join-Path $out "results.jsonl") $truth
}
"結果: $out"
