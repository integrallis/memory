# Copyright 2026 Integrallis Software, LLC
# SPDX-License-Identifier: Apache-2.0
# Preserve the exit code of Scoop's nested command script for CI's subprocess caller.
$global:LASTEXITCODE = 0
& "$env:SCOOP/apps/scoop/current/bin/scoop.ps1" @args
$commandSucceeded = $?
$commandExit = $LASTEXITCODE
if ($commandExit -ne 0) { exit $commandExit }
if (-not $commandSucceeded) { exit 1 }
exit 0
