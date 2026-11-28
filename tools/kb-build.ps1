<#
.SYNOPSIS
  重建本仓库的开发知识库：<仓库>/.kb/kb.sqlite

.DESCRIPTION
  kb-rag 引擎写死读取 <kb_root>/kb.sqlite。本仓库把**库本体**直接提交进 git
  （clone 下来即可 kb_search / kb_rag，不需要 Python/模型），只有重建才需要引擎与 Python 依赖。

  语料 = docs/kb/*.md（开发知识库正文）+ 仓库根目录 *.md（README / 开发经验总结 / 测试列表）。

.PARAMETER KbRoot
  知识库目录，默认 <仓库>/.kb。

.PARAMETER Engine
  kb_engine.py 路径；省略时自动在 ~/.dsh/profiles/*/node_modules/dsh-kb-rag/ 下查找。

.PARAMETER Force
  先删掉现有 kb.sqlite 再全量重建（默认增量：内容未变的文档会被跳过）。

.PARAMETER DryRun
  只打印将要入库的文件清单与字符数，不写库。

.EXAMPLE
  pwsh -File tools/kb-build.ps1
  pwsh -File tools/kb-build.ps1 -Force
  pwsh -File tools/kb-build.ps1 -DryRun
#>
[CmdletBinding()]
param(
    [string]$KbRoot,
    [string]$Engine,
    [switch]$Force,
    [switch]$DryRun
)

$ErrorActionPreference = 'Stop'

$RepoRoot = Split-Path -Parent $PSScriptRoot
if (-not $KbRoot) { $KbRoot = Join-Path $RepoRoot '.kb' }
$KbRoot = [System.IO.Path]::GetFullPath($KbRoot)

# ------------------------------------------------------------------ 语料
$corpus = @()
$kbDir = Join-Path $RepoRoot 'docs\kb'
if (Test-Path $kbDir) {
    $corpus += Get-ChildItem -Path $kbDir -Filter *.md -File | Sort-Object Name
}
$corpus += Get-ChildItem -Path $RepoRoot -Filter *.md -File | Sort-Object Name

if ($corpus.Count -eq 0) { throw '没有找到任何语料（docs/kb/*.md 或仓库根 *.md）' }

$totalChars = ($corpus | ForEach-Object { (Get-Content -Raw -Encoding UTF8 $_.FullName).Length } | Measure-Object -Sum).Sum
Write-Host ('语料 {0} 篇 / {1:N0} 字符' -f $corpus.Count, $totalChars) -ForegroundColor Cyan
foreach ($f in $corpus) {
    Write-Host ('  {0,-28} {1,8:N0} B' -f $f.Name, $f.Length)
}

if ($DryRun) {
    Write-Host 'DryRun：未写库。' -ForegroundColor Yellow
    return
}

# ------------------------------------------------------------------ 引擎
function Resolve-Engine {
    param([string]$Hint)
    if ($Hint) {
        if (-not (Test-Path $Hint)) { throw "找不到引擎：$Hint" }
        return (Resolve-Path $Hint).Path
    }
    $bases = @(
        (Join-Path $env:USERPROFILE '.dsh\profiles'),
        (Join-Path $env:APPDATA 'dsh\profiles')
    ) | Where-Object { Test-Path $_ }
    foreach ($b in $bases) {
        $hit = Get-ChildItem -Path $b -Recurse -Filter 'kb_engine.py' -File -ErrorAction SilentlyContinue |
            Where-Object { $_.FullName -like '*dsh-kb-rag*' } | Select-Object -First 1
        if ($hit) { return $hit.FullName }
    }
    throw '找不到 kb_engine.py，请用 -Engine 显式指定（形如 <DSH>/profiles/desktop/node_modules/dsh-kb-rag/kb_engine.py）'
}

$enginePath = Resolve-Engine -Hint $Engine
Write-Host "引擎：$enginePath" -ForegroundColor DarkGray

$python = (Get-Command python -ErrorAction SilentlyContinue).Source
if (-not $python) { throw 'PATH 里没有 python（切块与嵌入需要 pymupdf / faiss-cpu / sentence-transformers / torch）' }

New-Item -ItemType Directory -Force -Path $KbRoot | Out-Null
$dbPath = Join-Path $KbRoot 'kb.sqlite'

if ($Force -and (Test-Path $dbPath)) {
    Remove-Item $dbPath -Force
    Write-Host '已删除旧库（-Force 全量重建）' -ForegroundColor Yellow
}

# ------------------------------------------------------------------ 入库
$req = @{
    kb_root        = $KbRoot
    paths          = @($corpus | ForEach-Object { $_.FullName })
    async_if_large = $false
    force          = [bool]$Force
} | ConvertTo-Json -Depth 5

$tmp = Join-Path ([System.IO.Path]::GetTempPath()) ('kb-build-' + [guid]::NewGuid().ToString('N') + '.json')
[System.IO.File]::WriteAllText($tmp, $req, (New-Object System.Text.UTF8Encoding($false)))
try {
    $out = (Get-Content -Raw -Encoding UTF8 $tmp | & $python $enginePath ingest) -join "`n"
    if ($LASTEXITCODE -ne 0) { throw "ingest 失败（exit $LASTEXITCODE）：$out" }
    $resp = $out | ConvertFrom-Json
    if (-not $resp.ok) { throw "ingest 返回错误：$out" }
    $t = $resp.totals
    $line = '入库完成：added={0} updated={1} skipped={2} duplicates={3} errors={4} chunks={5} vectors={6}' -f $t.added, $t.updated, $t.skipped, $t.duplicates, $t.errors, $t.chunks, $t.vectors
    Write-Host $line -ForegroundColor Green
    if ($t.errors -gt 0) { Write-Warning "有 $($t.errors) 篇失败，请看输出里的 files 列表" }
}
finally {
    Remove-Item $tmp -Force -ErrorAction SilentlyContinue
}

# ------------------------------------------------------------------ 校验
$statsReq = @{ kb_root = $KbRoot } | ConvertTo-Json
$statsOut = ($statsReq | & $python $enginePath stats) -join "`n"
$s = $statsOut | ConvertFrom-Json
Write-Host ('库：{0} docs={1} chunks={2} vectors={3} chars={4:N0} health={5}' -f $s.db, $s.docs, $s.chunks, $s.vectors, $s.chars, $s.health.ok) -ForegroundColor Cyan
if (-not $s.health.ok) { Write-Warning ('health 不正常：' + $statsOut) }
if ($s.vectors -lt $s.chunks) { Write-Warning "向量少于分块（$($s.vectors)/$($s.chunks)）：嵌入链路可能没跑通" }
