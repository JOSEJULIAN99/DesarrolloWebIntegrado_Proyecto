<#
.SYNOPSIS
  Despliega gateway-service en Azure Container Apps usando Azure CLI (az).
  Requisito: az login y deploy/azure/.env completado a partir de .env.example.
#>
param(
    [string]$EnvFile = (Join-Path $PSScriptRoot '.env')
)

$ErrorActionPreference = 'Stop'
if (-not (Test-Path $EnvFile)) {
    throw "No se encontro $EnvFile. Copia .env.example a .env y completa los valores reales."
}

$cfg = @{}
foreach ($line in Get-Content $EnvFile) {
    $t = $line.Trim()
    if ($t -eq '' -or $t.StartsWith('#')) { continue }
    $idx = $t.IndexOf('=')
    if ($idx -lt 1) { continue }
    $cfg[$t.Substring(0, $idx).Trim()] = $t.Substring($idx + 1).Trim()
}

$rg = $cfg['AZURE_RESOURCE_GROUP']
$loc = $cfg['AZURE_LOCATION']
$envName = $cfg['AZURE_ENVIRONMENT']
$appName = $cfg['AZURE_APP_NAME']
$img = $cfg['GATEWAY_IMAGE']

Write-Host "==> Creando grupo de recursos $rg ($loc)" -ForegroundColor Cyan
az group create --name $rg --location $loc | Out-Null

Write-Host "==> Creando Container Apps Environment $envName" -ForegroundColor Cyan
az containerapp env create --name $envName --resource-group $rg --location $loc | Out-Null

Write-Host "==> Desplegando $appName ($img)" -ForegroundColor Cyan
az containerapp up `
    --name $appName `
    --resource-group $rg `
    --environment $envName `
    --image $img `
    --ingress external `
    --target-port 8080 `
    --min-replicas 1 `
    --max-replicas 1 `
    --cpu 0.5 `
    --memory 1.0Gi `
    --env-vars `
        "SPRING_PROFILES_ACTIVE=prod" `
        "JWT_SECRET=$($cfg['JWT_SECRET'])" `
        "INTERNAL_API_KEY=$($cfg['INTERNAL_API_KEY'])" `
        "AUTH_SERVICE_URL=$($cfg['AUTH_SERVICE_URL'])" `
        "CURSOS_SERVICE_URL=$($cfg['CURSOS_SERVICE_URL'])" `
        "PEDIDOS_SERVICE_URL=$($cfg['PEDIDOS_SERVICE_URL'])" `
        "WHATSAPP_SERVICE_URL=$($cfg['WHATSAPP_SERVICE_URL'])" `
        "COMPROBANTES_SERVICE_URL=$($cfg['COMPROBANTES_SERVICE_URL'])" `
        "CORS_ALLOWED_ORIGINS=$($cfg['CORS_ALLOWED_ORIGINS'])" `
        "SECURITY_TRUSTED_PROXIES=$($cfg['SECURITY_TRUSTED_PROXIES'])" `
        "GATEWAY_READ_TIMEOUT=$($cfg['GATEWAY_READ_TIMEOUT'])" `
        "FRONTEND_PROXY_ENABLED=false" `
        "FRONTEND_DEV_URL="

Write-Host "==> Despliegue completado. Verifica /actuator/health." -ForegroundColor Green
