[CmdletBinding()]
param(
    [ValidateSet("demo", "verify", "bench", "evaluate")][string]$Mode = "demo",
    [ValidateSet("reader", "manager", "chat")][string]$Role = "reader",
    [int]$RedisPort = 16379,
    [string]$JdkHome,
    [int]$Pairs = 30,
    [int]$Concurrency = 16,
    [int]$RampMs = 0,
    [string]$Dataset,
    [switch]$PromptGuard,
    [switch]$SkipBuild,
    [switch]$UseCentral
)

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $PSScriptRoot
$oldHome = $env:JAVA_HOME
$oldPath = $env:Path
$oldPythonEncoding = $env:PYTHONIOENCODING
Push-Location -LiteralPath $root
try {
    if (-not $JdkHome -and (Test-Path -LiteralPath ".local/jdk-home.txt")) {
        $JdkHome = (Get-Content -LiteralPath ".local/jdk-home.txt" -Raw).Trim()
    }
    if (-not $JdkHome) { $JdkHome = $env:JAVA_HOME }
    if ($JdkHome) {
        $env:JAVA_HOME = $JdkHome
        $env:Path = "$JdkHome\bin;$env:Path"
    }
    $release = & javac -version
    if ($release -notmatch "^javac 21\.") { throw "Use -JdkHome with a JDK 21 directory." }
    $env:PYTHONIOENCODING = "utf-8"
    $python = ".venv\Scripts\python.exe"
    if (-not (Test-Path -LiteralPath $python)) {
        & python -m venv .venv
        if ($LASTEXITCODE -ne 0) { throw "Python 3.10+ required." }
    }
    & $python -c "import importlib.util as u, sys; sys.exit(not all(u.find_spec(m) for m in 'fastapi uvicorn httpx redis jwt aiohttp'.split()))"
    if ($LASTEXITCODE -ne 0) {
        & $python -m pip install -r requirements-dev.txt
        if ($LASTEXITCODE -ne 0) { throw "Dependency installation failed." }
    }
    if (-not $SkipBuild) {
        $buildOptions = @("-ntp", "-B")
        if ($UseCentral) { $buildOptions += @("-gs", "scripts/central.xml") }
        if ($Mode -ne "verify") { $buildOptions += "-DskipTests" }
        & mvn @buildOptions package
        if ($LASTEXITCODE -ne 0) { throw "Java build failed." }
    }
    if ($Mode -eq "verify") {
        & $python -m unittest sidecar.test_services -v
        if ($LASTEXITCODE -ne 0) { throw "Service tests failed." }
    }
    $labArgs = @("-u", "-m", "scripts.lab", $Mode, "--redis-port", "$RedisPort", "--role", $Role,
        "--pairs", "$Pairs", "--concurrency", "$Concurrency", "--ramp-ms", "$RampMs")
    if ($PromptGuard) { $labArgs += @("--backend", "promptguard") }
    if ($Dataset) { $labArgs += @("--dataset", $Dataset) }
    & $python @labArgs
    if ($LASTEXITCODE -ne 0) { throw "ShieldGate lab failed." }
} finally {
    $env:JAVA_HOME = $oldHome
    $env:Path = $oldPath
    $env:PYTHONIOENCODING = $oldPythonEncoding
    Pop-Location
}
