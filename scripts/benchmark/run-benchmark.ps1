<#
.SYNOPSIS
    JCodeIndex M3 精度基准：在固定的人工标注样本上度量 detect_dead_code / framework_usage /
    read_write_asymmetry / audit_config_tree 的 high 候选与分类结果。

.DESCRIPTION
    流程（全程离线，不启动 MCP stdio 服务器，不访问网络）：
      1. 将 scripts/benchmark/fixture 复制到 -WorkDir\project；
      2. 运行 `java -jar <jar> index --project-root <project> --data-dir <work>\data`
         建立临时索引；
      3. 运行 `java -jar <jar> audit all --project-root <project> --data-dir <work>\data
          --format json --out <work>\out`；
      3b. 额外运行 `audit dead-code --include-fields --format json --out <work>\out-fields`，
          断言其中 framework_usage 包含 @Autowired 字段注入（bench.App.injectedProps -> injected_field）；
      4. 读取生成的 audit JSON 报告，与 scripts/benchmark/ground-truth.json 比对；
      5. 写出确定性的 <work>\result.json 并打印摘要；任何断言不符时退出码为 1。

    口径：
      high 候选 = dead_code findings 中 confidence == "high" 的符号；
      TP = high 候选 ∩ high_eligible_truth，FP = high 候选 − high_eligible_truth，
      FN = high_eligible_truth − high 候选；
      precision = TP/(TP+FP)，recall_proxy = TP/(TP+FN)。
      medium 候选、uncertain、framework_usage、read_write_asymmetry、config_* 单列对比，不计入 high 指标。

.PARAMETER Jar
    待测 jar，默认 <repo>\target\java-code-indexer-3.2.0.jar；相对路径按仓库根解析。

.PARAMETER WorkDir
    工作目录（会被清空重建），默认 <repo>\target\benchmark\work\3.2.0。

.PARAMETER GroundTruth
    人工标注真值文件，默认 scripts\benchmark\ground-truth.json。

.PARAMETER KeepLogs
    保留临时索引与日志（默认就保留；该开关仅为显式兼容保留，不影响行为）。

.EXAMPLE
    pwsh -File scripts\benchmark\run-benchmark.ps1
    pwsh -File scripts\benchmark\run-benchmark.ps1 -Jar target\java-code-indexer-3.1.0.jar -WorkDir target\benchmark\work\baseline-3.1.0
#>
[CmdletBinding()]
param(
    [string]$Jar = "",
    [string]$WorkDir = "",
    [string]$GroundTruth = "",
    [switch]$KeepLogs
)

Set-StrictMode -Version 2.0
$ErrorActionPreference = 'Stop'

$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$repoRoot = (Resolve-Path -LiteralPath (Join-Path $scriptDir '..\..')).Path
$fixtureDir = Join-Path $scriptDir 'fixture'

if ([string]::IsNullOrWhiteSpace($Jar)) {
    $Jar = Join-Path $repoRoot 'target\java-code-indexer-3.2.0.jar'
} elseif (-not [System.IO.Path]::IsPathRooted($Jar)) {
    $Jar = Join-Path $repoRoot $Jar
}
if (-not (Test-Path -LiteralPath $Jar -PathType Leaf)) {
    throw "找不到待测 jar：$Jar（请先执行 mvn -o -q -DskipTests package）"
}
$Jar = (Resolve-Path -LiteralPath $Jar).Path

if ([string]::IsNullOrWhiteSpace($WorkDir)) {
    $WorkDir = Join-Path $repoRoot 'target\benchmark\work\3.2.0'
} elseif (-not [System.IO.Path]::IsPathRooted($WorkDir)) {
    $WorkDir = Join-Path $repoRoot $WorkDir
}
if ([string]::IsNullOrWhiteSpace($GroundTruth)) {
    $GroundTruth = Join-Path $scriptDir 'ground-truth.json'
} elseif (-not [System.IO.Path]::IsPathRooted($GroundTruth)) {
    $GroundTruth = Join-Path $repoRoot $GroundTruth
}
if (-not (Test-Path -LiteralPath $GroundTruth -PathType Leaf)) { throw "找不到 ground-truth：$GroundTruth" }

$java = 'java'
if (-not [string]::IsNullOrWhiteSpace($env:JAVA_HOME)) {
    $candidate = Join-Path $env:JAVA_HOME 'bin\java.exe'
    if (Test-Path -LiteralPath $candidate -PathType Leaf) { $java = $candidate }
}
# 清空并重建工作目录（仅限 -WorkDir 指向的路径）
if (Test-Path -LiteralPath $WorkDir) {
    Remove-Item -LiteralPath $WorkDir -Recurse -Force
}
$projectDir = Join-Path $WorkDir 'project'
$dataDir = Join-Path $WorkDir 'data'
$outDir = Join-Path $WorkDir 'out'
$logDir = Join-Path $WorkDir 'logs'
foreach ($d in @($projectDir, $dataDir, $outDir, $logDir)) { New-Item -ItemType Directory -Path $d -Force | Out-Null }
Copy-Item -Path (Join-Path $fixtureDir '*') -Destination $projectDir -Recurse -Force

function Quote-Arg {
    param([string]$a)
    if ($a -match '\s') { return '"' + ($a -replace '"', '\"') + '"' }
    return $a
}

function Invoke-Tool {
    param(
        [string]$ToolJar,
        [string[]]$ToolArgs,
        [string]$OutLog,
        [string]$ErrLog
    )
    # 用 PowerShell 原生命令重定向；临时放宽 ErrorActionPreference，避免日志里任何 stderr 行被当作终止错误。
    $prev = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        & $java '-Dfile.encoding=UTF-8' '-jar' $ToolJar @ToolArgs 1> $OutLog 2> $ErrLog
        $code = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $prev
    }
    return $code
}

Write-Host "[benchmark] jar      : $Jar"
Write-Host "[benchmark] work dir : $WorkDir"

$indexExit = Invoke-Tool -ToolJar $Jar -ToolArgs @('index', '--project-root', $projectDir, '--data-dir', $dataDir) `
    -OutLog (Join-Path $logDir 'index.out.log') -ErrLog (Join-Path $logDir 'index.err.log')
if ($indexExit -ne 0) { throw "index 失败（exit=$indexExit），见 $(Join-Path $logDir 'index.err.log')" }

$auditExit = Invoke-Tool -ToolJar $Jar -ToolArgs @('audit', 'all', '--project-root', $projectDir, '--data-dir', $dataDir, '--format', 'json', '--out', $outDir) `
    -OutLog (Join-Path $logDir 'audit.out.log') -ErrLog (Join-Path $logDir 'audit.err.log')
if ($auditExit -ne 0) { throw "audit 失败（exit=$auditExit），见 $(Join-Path $logDir 'audit.err.log')" }

# 额外的字段展开审计：覆盖 @Autowired 字段注入（默认 include_fields=false 时字段按 field_excluded_by_default 折叠）。
$outFieldsDir = Join-Path $WorkDir 'out-fields'
New-Item -ItemType Directory -Path $outFieldsDir -Force | Out-Null
$auditFieldsExit = Invoke-Tool -ToolJar $Jar -ToolArgs @('audit', 'dead-code', '--project-root', $projectDir, '--data-dir', $dataDir, '--format', 'json', '--out', $outFieldsDir, '--include-fields') `
    -OutLog (Join-Path $logDir 'audit-fields.out.log') -ErrLog (Join-Path $logDir 'audit-fields.err.log')
if ($auditFieldsExit -ne 0) { throw "audit dead-code --include-fields 失败（exit=$auditFieldsExit），见 $(Join-Path $logDir 'audit-fields.err.log')" }

$verOutLog = Join-Path $logDir 'version.out.log'
$verErrLog = Join-Path $logDir 'version.err.log'
$verExit = Invoke-Tool -ToolJar $Jar -ToolArgs @('--version') -OutLog $verOutLog -ErrLog $verErrLog
if ($verExit -ne 0) { throw "--version 失败（exit=$verExit）" }
$verText = ''
if (Test-Path -LiteralPath $verOutLog) { $verText += (Get-Content -LiteralPath $verOutLog -Raw) }
if (Test-Path -LiteralPath $verErrLog) { $verText += (Get-Content -LiteralPath $verErrLog -Raw) }
$versionOut = @($verText -split "`r?`n" | Where-Object { -not [string]::IsNullOrWhiteSpace($_) }) -join ' '
$jsonFiles = @(Get-ChildItem -LiteralPath $outDir -Filter '*.json' -File | Sort-Object Name)
if ($jsonFiles.Count -eq 0) { throw "audit 没有生成 JSON 报告：$outDir" }
$reportFile = $jsonFiles[$jsonFiles.Count - 1]
$report = Get-Content -LiteralPath $reportFile.FullName -Raw -Encoding UTF8 | ConvertFrom-Json
$gt = Get-Content -LiteralPath $GroundTruth -Raw -Encoding UTF8 | ConvertFrom-Json

$failures = New-Object System.Collections.ArrayList

function Normalize-List {
    param($Items)
    $out = @()
    if ($null -ne $Items) { $out = @($Items | Where-Object { $null -ne $_ } | ForEach-Object { [string]$_ } | Sort-Object -Unique) }
    return , $out
}

function Compare-Sets {
    param([string]$Label, $Expected, $Actual)
    $exp = Normalize-List $Expected
    $act = Normalize-List $Actual
    $missing = @($exp | Where-Object { $act -notcontains $_ })
    $extra = @($act | Where-Object { $exp -notcontains $_ })
    if ($missing.Count -gt 0 -or $extra.Count -gt 0) {
        [void]$failures.Add("$Label 集合不符：缺失=[$($missing -join ', ')] 多出=[$($extra -join ', ')]")
    }
    return [pscustomobject]@{ label = $Label; expected = $exp; actual = $act; missing = $missing; unexpected = $extra; ok = ($missing.Count -eq 0 -and $extra.Count -eq 0) }
}

function Compare-Mapping {
    param([string]$Label, $ExpectedObj, [hashtable]$ActualMap)
    $expKeys = @($ExpectedObj.PSObject.Properties | ForEach-Object { $_.Name } | Sort-Object -Unique)
    $actualKeys = @($ActualMap.Keys | Sort-Object -Unique)
    $missing = @($expKeys | Where-Object { -not $ActualMap.ContainsKey($_) })
    $extra = @($actualKeys | Where-Object { $expKeys -notcontains $_ })
    $reasonMismatch = @()
    foreach ($k in $expKeys) {
        if ($ActualMap.ContainsKey($k)) {
            $expectedReason = [string]$ExpectedObj.PSObject.Properties[$k].Value
            if ([string]$ActualMap[$k] -ne $expectedReason) {
                $reasonMismatch += "$k(期望 $expectedReason 实际 $($ActualMap[$k]))"
            }
        }
    }
    if ($missing.Count -gt 0 -or $extra.Count -gt 0 -or $reasonMismatch.Count -gt 0) {
        [void]$failures.Add("$Label 不符：缺失=[$($missing -join ', ')] 多出=[$($extra -join ', ')] 原因不一致=[$($reasonMismatch -join '; ')]")
    }
}

function Assert-Equal {
    param([string]$Label, $Expected, $Actual)
    if ([string]$Expected -ne [string]$Actual) {
        [void]$failures.Add("${Label} 不符：期望 $Expected 实际 $Actual")
    }
}

$findings = @($report.findings)
function Get-Findings([string]$Type) {
    return , @($findings | Where-Object { $_.type -eq $Type })
}

# ---------- dead_code ----------
$dead = Get-Findings 'dead_code'
$high = @($dead | Where-Object { $_.confidence -eq 'high' })
$medium = @($dead | Where-Object { $_.confidence -eq 'medium' })
$truth = Normalize-List $gt.dead_code.high_eligible_truth
$expectedHigh = Normalize-List $gt.dead_code.high_expected
$highQns = Normalize-List @($high | ForEach-Object { $_.qualified_name })
$mediumQns = Normalize-List @($medium | ForEach-Object { $_.qualified_name })

$tp = @($highQns | Where-Object { $truth -contains $_ })
$fp = @($highQns | Where-Object { $truth -notcontains $_ })
$fn = @($truth | Where-Object { $highQns -notcontains $_ })
if (($tp.Count + $fp.Count) -eq 0) { $precision = 1.0 } else { $precision = [math]::Round($tp.Count / [double]($tp.Count + $fp.Count), 4) }
if (($tp.Count + $fn.Count) -eq 0) { $recall = 1.0 } else { $recall = [math]::Round($tp.Count / [double]($tp.Count + $fn.Count), 4) }

[void](Compare-Sets 'dead_code high 候选' $expectedHigh $highQns)
[void](Compare-Sets 'dead_code medium 候选' $gt.dead_code.public_surface_expected_medium $mediumQns)
[void](Compare-Sets 'uncertain 覆盖的 true-positive 集合' $gt.dead_code.high_expected $tp)

$uncertainFindings = Get-Findings 'dead_code_uncertain'
$actualUncertainMap = @{}
foreach ($f in $uncertainFindings) { $actualUncertainMap[[string]$f.qualified_name] = [string]$f.reason }
Compare-Mapping 'dead_code_uncertain 归类' $gt.dead_code.uncertain_expected $actualUncertainMap

# ---------- framework_usage ----------
$fwFindings = Get-Findings 'framework_usage'
$actualFwMap = @{}
foreach ($f in $fwFindings) { $actualFwMap[[string]$f.qualified_name] = [string]$f.reason }
Compare-Mapping 'framework_usage 归类' $gt.framework_usage $actualFwMap

# ---------- framework_usage（--include-fields；覆盖 @Autowired 字段注入） ----------
$fieldJsonFiles = @(Get-ChildItem -LiteralPath $outFieldsDir -Filter '*.json' -File | Sort-Object Name)
if ($fieldJsonFiles.Count -eq 0) { throw "audit dead-code --include-fields 没有生成 JSON 报告：$outFieldsDir" }
$fieldReport = Get-Content -LiteralPath $fieldJsonFiles[$fieldJsonFiles.Count - 1].FullName -Raw -Encoding UTF8 | ConvertFrom-Json
$actualFwFieldMap = @{}
foreach ($f in @($fieldReport.findings | Where-Object { $_.type -eq 'framework_usage' })) { $actualFwFieldMap[[string]$f.qualified_name] = [string]$f.reason }
$expectedFwField = $gt.framework_usage_include_fields_expected
$fwFieldProblems = @()
foreach ($p in $expectedFwField.PSObject.Properties) {
    $k = [string]$p.Name
    if (-not $actualFwFieldMap.ContainsKey($k)) { $fwFieldProblems += $k }
    elseif ($actualFwFieldMap[$k] -ne [string]$p.Value) { $fwFieldProblems += "$k(期望 $($p.Value) 实际 $($actualFwFieldMap[$k]))" }
}
if ($fwFieldProblems.Count -gt 0) { [void]$failures.Add("framework_usage --include-fields 集合不符：缺失或原因不一致=[$($fwFieldProblems -join ', ')]") }
$injectedFieldUsage = [ordered]@{}
foreach ($p in $expectedFwField.PSObject.Properties) {
    $k = [string]$p.Name
    if ($actualFwFieldMap.ContainsKey($k)) { $injectedFieldUsage[$k] = $actualFwFieldMap[$k] } else { $injectedFieldUsage[$k] = $null }
}

# ---------- read_write_asymmetry ----------
$asymFindings = Get-Findings 'read_write_asymmetry'
$asymQns = Normalize-List @($asymFindings | ForEach-Object { $_.qualified_name })
[void](Compare-Sets 'read_write_asymmetry' $gt.read_write_asymmetry_expected $asymQns)

# ---------- config_unbound ----------
$unboundFindings = Get-Findings 'config_unbound'
$unboundKeys = Normalize-List @($unboundFindings | ForEach-Object { $_.details.normalized_key })
[void](Compare-Sets 'config_unbound' $gt.config_unbound_expected $unboundKeys)

# ---------- config_bound_but_unread ----------
$unreadFindings = Get-Findings 'config_bound_but_unread'
$unreadIds = Normalize-List @($unreadFindings | ForEach-Object { [string]$_.details.owner_qualified_name + '#' + [string]$_.details.field_name })
[void](Compare-Sets 'config_bound_but_unread' $gt.config_bound_but_unread_expected $unreadIds)

# ---------- summary counts ----------
$actualByType = @{}
foreach ($g in ($findings | Group-Object -Property type)) { $actualByType[[string]$g.Name] = [int]$g.Count }
$expectedByType = $gt.expected_summary.by_type
$expTypeNames = @($expectedByType.PSObject.Properties | ForEach-Object { $_.Name })
foreach ($t in $expTypeNames) {
    Assert-Equal "summary.by_type.$t" ([string]$expectedByType.PSObject.Properties[$t].Value) ([string]$actualByType[$t])
}
$extraTypes = @($actualByType.Keys | Where-Object { $expTypeNames -notcontains $_ } | Sort-Object)
if ($extraTypes.Count -gt 0) { [void]$failures.Add("summary.by_type 多出类型：[$($extraTypes -join ', ')]") }

$summary = $report.summary
Assert-Equal 'summary.findings_total' ([string]$gt.expected_summary.findings_total) ([string]$summary.findings_total)
Assert-Equal 'summary.dead_code.high_confidence' ([string]$gt.expected_summary.dead_code_high_total) ([string]$summary.dead_code.high_confidence)
Assert-Equal 'summary.dead_code.medium_confidence' ([string]$gt.expected_summary.dead_code_medium_total) ([string]$summary.dead_code.medium_confidence)
Assert-Equal 'summary.half_wired.components_total' ([string]$gt.expected_summary.half_wired_components_total) ([string]$summary.half_wired.components_total)

# ---------- result.json（确定性：不含时间戳、主机路径） ----------
$sortedByType = [ordered]@{}
foreach ($k in ($actualByType.Keys | Sort-Object)) { $sortedByType[$k] = $actualByType[$k] }
$sortedUncertain = [ordered]@{}
foreach ($k in ($actualUncertainMap.Keys | Sort-Object)) { $sortedUncertain[$k] = $actualUncertainMap[$k] }
$sortedFw = [ordered]@{}
foreach ($k in ($actualFwMap.Keys | Sort-Object)) { $sortedFw[$k] = $actualFwMap[$k] }
$sortedMedium = Normalize-List @($mediumQns)
$checkOk = ($failures.Count -eq 0)

$result = [ordered]@{
    benchmark          = [string]$gt.benchmark
    schema_version     = 1
    jar                = [ordered]@{
        file    = (Split-Path -Leaf $Jar)
        sha256  = (Get-FileHash -LiteralPath $Jar -Algorithm SHA256).Hash.ToLowerInvariant()
        version = $versionOut
    }
    audit              = [ordered]@{
        findings_total = [int]$summary.findings_total
        by_type        = $sortedByType
    }
    dead_code          = [ordered]@{
        high_candidates        = $high.Count
        medium_candidates      = $medium.Count
        truth_high_eligible    = $truth.Count
        tp                     = $tp.Count
        fp                     = $fp.Count
        fn                     = $fn.Count
        precision              = $precision
        recall_proxy           = $recall
        tp_symbols             = $tp
        fp_symbols             = $fp
        fn_symbols             = $fn
        high_candidates_listed = $highQns
        medium_candidates_listed = $sortedMedium
        uncertain              = $sortedUncertain
        framework_usage        = $sortedFw
    }
    read_write_asymmetry = $asymQns
    framework_usage_include_fields = $injectedFieldUsage
    config_unbound       = $unboundKeys
    config_bound_but_unread = $unreadIds
    checks               = [ordered]@{
        ok       = $checkOk
        failures = @($failures | ForEach-Object { [string]$_ })
    }
}

$resultPath = Join-Path $WorkDir 'result.json'
$utf8NoBom = New-Object System.Text.UTF8Encoding($false)
[System.IO.File]::WriteAllText($resultPath, ($result | ConvertTo-Json -Depth 10) + "`n", $utf8NoBom)

Write-Host "[benchmark] report   : $($reportFile.FullName)"
Write-Host "[benchmark] result   : $resultPath"
Write-Host "[benchmark] version  : $versionOut"
Write-Host "[benchmark] audit    : findings_total=$($summary.findings_total) by_type=$((($sortedByType.Keys | ForEach-Object { "$_=$($sortedByType[$_])" }) -join ', '))"
Write-Host "[benchmark] dead_code high: TP=$($tp.Count) FP=$($fp.Count) FN=$($fn.Count) precision=$precision recall_proxy=$recall (truth_high_eligible=$($truth.Count))"
Write-Host "[benchmark] dead_code medium: $($mediumQns.Count) -> $($mediumQns -join ', ')"
Write-Host "[benchmark] framework_usage: $($fwFindings.Count) | read_write_asymmetry: $($asymQns.Count) -> $($asymQns -join ', ')"
Write-Host "[benchmark] framework_usage --include-fields: $((($injectedFieldUsage.Keys | ForEach-Object { "$_=$($injectedFieldUsage[$_])" }) -join ', '))"
Write-Host "[benchmark] config_unbound: $($unboundKeys -join ', ') | config_bound_but_unread: $($unreadIds -join ', ')"
if (-not $checkOk) {
    Write-Host "[benchmark] FAILED checks:"
    foreach ($f in $failures) { Write-Host "  - $f" }
    exit 1
}
Write-Host "[benchmark] OK: all checks passed"
exit 0
