<#
.SYNOPSIS
    Pure helpers for verifying that a MySQL listener belongs to a specific bank-ledger test instance.

.DESCRIPTION
    A01-R1 supplementary: ownership is decided by parsing the full Windows command line into arguments
    (quote- and space-aware, CommandLineToArgvW-style backslash/quote handling) and comparing complete
    argument values, never by substring matching. --datadir is normalised to an absolute path and compared
    exactly (case-insensitive, trailing separators ignored); --port must equal the expected port; the
    --no-defaults, --bind-address=127.0.0.1 and --mysqlx=0 flags must be present as exact arguments.

    This file only defines functions; it performs no action on import. It is dot-sourced by test-mysql.ps1
    and can be dot-sourced on its own for pure-function tests with synthetic command lines.
#>

function ConvertTo-CommandLineTokens {
    <#
    .SYNOPSIS
        Split a Windows command line into arguments, honouring double quotes and backslash escapes.
    #>
    param([string]$CommandLine)

    $tokens = New-Object System.Collections.ArrayList
    if ([string]::IsNullOrEmpty($CommandLine)) { return @() }

    $current = New-Object System.Text.StringBuilder
    $inQuotes = $false
    $hasToken = $false
    $i = 0

    while ($i -lt $CommandLine.Length) {
        $code = [int]$CommandLine[$i]

        if ($code -eq 92) {
            # Backslash run: 2n backslashes -> n literal backslashes; (2n+1) before a quote -> n backslashes + literal quote.
            $backslashes = 0
            while ($i -lt $CommandLine.Length -and [int]$CommandLine[$i] -eq 92) {
                $backslashes++
                $i++
            }
            if ($i -lt $CommandLine.Length -and [int]$CommandLine[$i] -eq 34) {
                $pairs = [int][math]::Floor($backslashes / 2)
                if ($pairs -gt 0) { [void]$current.Append([string]::new([char]92, $pairs)) }
                if ($backslashes % 2 -eq 1) {
                    [void]$current.Append([char]34)
                } else {
                    $inQuotes = -not $inQuotes
                }
                $hasToken = $true
                $i++
            } else {
                if ($backslashes -gt 0) { [void]$current.Append([string]::new([char]92, $backslashes)) }
                $hasToken = $true
            }
            continue
        }

        if ($code -eq 34) {
            $inQuotes = -not $inQuotes
            $hasToken = $true
            $i++
            continue
        }

        if (-not $inQuotes -and ($code -eq 32 -or $code -eq 9)) {
            if ($hasToken) {
                [void]$tokens.Add($current.ToString())
                $current = New-Object System.Text.StringBuilder
                $hasToken = $false
            }
            $i++
            continue
        }

        [void]$current.Append($CommandLine[$i])
        $hasToken = $true
        $i++
    }

    if ($hasToken) { [void]$tokens.Add($current.ToString()) }
    return $tokens.ToArray()
}

function ConvertTo-NormalizedFilePath {
    param([string]$Path)
    if ([string]::IsNullOrWhiteSpace($Path)) { return '' }
    try {
        $full = [System.IO.Path]::GetFullPath($Path)
    } catch {
        return ''
    }
    if ($full.Length -gt 3) {
        $full = $full.TrimEnd([char[]]@([char]92, [char]47))
    }
    return $full
}

function Test-IsOwnListenerCommandLine {
    <#
    .SYNOPSIS
        $true only when the command line proves this is the mysqld for exactly $ExpectedDataDir on exactly $ExpectedPort.
    .NOTES
        The process executable name and listen address are checked separately by the caller from OS process/connection data.
    #>
    param(
        [string]$CommandLine,
        [string]$ExpectedDataDir,
        [int]$ExpectedPort
    )

    if ([string]::IsNullOrWhiteSpace($CommandLine)) { return $false }
    $expectedData = ConvertTo-NormalizedFilePath $ExpectedDataDir
    if ([string]::IsNullOrEmpty($expectedData)) { return $false }

    $hasNoDefaults = $false
    $dataDirMatches = $false
    $portMatches = $false
    $bindMatches = $false
    $mysqlxDisabled = $false

    foreach ($token in (ConvertTo-CommandLineTokens $CommandLine)) {
        if ($token -ieq '--no-defaults') {
            $hasNoDefaults = $true
            continue
        }
        if ($token -match '^--datadir=(?<value>.*)$') {
            $candidate = ConvertTo-NormalizedFilePath $Matches['value']
            if ($candidate.Length -gt 0 -and [string]::Equals($candidate, $expectedData, [System.StringComparison]::OrdinalIgnoreCase)) {
                $dataDirMatches = $true
            }
            continue
        }
        if ($token -match '^--port=(?<value>[0-9]+)$') {
            $parsed = 0
            if ([int]::TryParse($Matches['value'], [ref]$parsed) -and $parsed -eq $ExpectedPort) {
                $portMatches = $true
            }
            continue
        }
        if ($token -ieq '--bind-address=127.0.0.1') {
            $bindMatches = $true
            continue
        }
        if ($token -match '^--mysqlx=(?<value>[A-Za-z0-9]+)$') {
            $value = $Matches['value']
            if ($value -ieq '0' -or $value -ieq 'OFF' -or $value -ieq 'false') {
                $mysqlxDisabled = $true
            }
            continue
        }
    }

    return ($hasNoDefaults -and $dataDirMatches -and $portMatches -and $bindMatches -and $mysqlxDisabled)
}
