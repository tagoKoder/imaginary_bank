#requires -Version 5.1
[CmdletBinding()]
param(
    [string]$BaseUrl = 'http://localhost:8180',
    [string]$AdminUsername = 'bankadmin'
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$realmFile = Join-Path $root 'infra\local\keycloak\realm\imaginary-bank-realm.json'
if (-not (Test-Path -LiteralPath $realmFile)) { throw "JSON no encontrado: $realmFile" }
if ($BaseUrl -notmatch '^http://(localhost|127\.0\.0\.1):8180/?$') { throw 'Solo se permite Keycloak local (puerto 8180)' }
$BaseUrl = $BaseUrl.TrimEnd('/')
$mfaFile = Join-Path $root 'infra\local\keycloak\config\imaginary-bank-mfa.json'
if (-not (Test-Path -LiteralPath $mfaFile)) { throw 'Missing MFA manifest' }
$mfa = Get-Content -LiteralPath $mfaFile -Raw -Encoding UTF8 | ConvertFrom-Json
$otpDesired = $mfa.registrationRequiredAction

if (
    $null -eq $otpDesired -or
    $otpDesired.alias -cne 'CONFIGURE_TOTP' -or
    $otpDesired.enabled -isnot [bool] -or
    -not $otpDesired.enabled -or
    $otpDesired.defaultAction -isnot [bool] -or
    -not $otpDesired.defaultAction
) {
    throw 'MFA registration manifest must require CONFIGURE_TOTP for new users'
}
if ($mfa.clientId -ne 'imaginary-bank-bff' -or $mfa.flowAlias -ne 'imaginary-bank-browser-mfa-v1' -or @($mfa.executions).Count -ne 2 -or $mfa.executions[0].provider -ne 'auth-username-password-form' -or $mfa.executions[0].reference -ne 'pwd' -or $mfa.executions[1].provider -ne 'auth-otp-form' -or $mfa.executions[1].reference -ne 'otp') { throw 'Unexpected MFA manifest' }
$realm = Get-Content -LiteralPath $realmFile -Raw -Encoding UTF8 | ConvertFrom-Json
if ($realm.realm -ne 'imaginary-bank') { throw 'Realm inesperado' }
$expected = @('imaginary-bank-bff','imaginary-bank-identity-service','imaginary-bank-account-service','imaginary-bank-ledger-service','imaginary-bank-bff-service')
$declared = @($realm.clients | ForEach-Object { $_.clientId })
if (@($declared).Count -ne 5 -or @($expected | Where-Object { $declared -notcontains $_ }).Count -gt 0) { throw 'El JSON no contiene exactamente los cinco clientes esperados' }

# Credencial temporal solo en memoria; no se imprime.
$secure = Read-Host 'Contraseña del administrador de master' -AsSecureString
$bstr = [IntPtr]::Zero
try {
    $bstr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($secure)
    $password = [Runtime.InteropServices.Marshal]::PtrToStringBSTR($bstr)
    $tokenResponse = Invoke-RestMethod -Method Post -Uri "$BaseUrl/realms/master/protocol/openid-connect/token" -ContentType 'application/x-www-form-urlencoded' -Body @{
        grant_type='password'; client_id='admin-cli'; username=$AdminUsername; password=$password
    }
} finally {
    $password = $null
    if ($bstr -ne [IntPtr]::Zero) { [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($bstr) }
}
$headers = @{ Authorization = "Bearer $($tokenResponse.access_token)" }
$api = "$BaseUrl/admin/realms/imaginary-bank"
function Write-APIJson {
    param([string]$Method,[string]$Uri,[object]$Value)
    $bytes = [Text.Encoding]::UTF8.GetBytes((ConvertTo-Json -InputObject $Value -Depth 80 -Compress))
    Invoke-RestMethod -Uri $Uri -Method $Method -Headers $headers -Body $bytes -ContentType 'application/json;charset=utf-8' | Out-Null
}
function Get-StatusCode {
    param($ErrorRecord)
    if ($ErrorRecord.Exception.Response) { return [int]$ErrorRecord.Exception.Response.StatusCode }
    return 0
}
$realmExists = $true
try { Invoke-RestMethod -Uri $api -Headers $headers | Out-Null }
catch { if ((Get-StatusCode $_) -eq 404) { $realmExists = $false } else { throw } }
if (-not $realmExists) {
    Write-Host 'Creando realm completo desde JSON...' -ForegroundColor Cyan
    Write-APIJson -Method Post -Uri "$BaseUrl/admin/realms" -Value $realm
} else {
    Write-Host 'Realm existente: usuarios y datos preservados.' -ForegroundColor Cyan
    # Actualiza únicamente los ajustes globales declarados; preserva usuarios y credenciales.
    $currentRealm = Invoke-RestMethod -Method Get -Uri $api -Headers $headers
    $settings = @(
        'registrationAllowed',
        'registrationEmailAsUsername',
        'verifyEmail',
        'loginWithEmailAllowed',
        'duplicateEmailsAllowed',
        'resetPasswordAllowed',
        'editUsernameAllowed',
        'bruteForceProtected'
    )
    foreach ($setting in $settings) {
        $prop = $realm.PSObject.Properties[$setting]
        if ($null -ne $prop) {
            $currentRealm | Add-Member -NotePropertyName $setting -NotePropertyValue $prop.Value -Force
        }
    }
    Write-APIJson -Method Put -Uri $api -Value $currentRealm
    Write-Host 'PASS: propiedades globales del realm sincronizadas.' -ForegroundColor Green
    foreach ($role in @($realm.roles.realm)) {
        $roleUrl = "$api/roles/$([Uri]::EscapeDataString($role.name))"
        $found = $true
        try { Invoke-RestMethod -Uri $roleUrl -Headers $headers | Out-Null }
        catch { if ((Get-StatusCode $_) -eq 404) { $found=$false } else { throw } }
        if (-not $found) { Write-APIJson -Method Post -Uri "$api/roles" -Value $role }
    }
    $existingGroups = @((Invoke-RestMethod -Uri "$api/groups?first=0&max=100" -Headers $headers) | ForEach-Object { $_ })
    foreach ($group in @($realm.groups)) {
        if (-not @($existingGroups | Where-Object { $_.name -eq $group.name }).Count) {
            Write-APIJson -Method Post -Uri "$api/groups" -Value $group
        }
    }
    foreach ($client in @($realm.clients)) {
        $found = @((Invoke-RestMethod -Uri "$api/clients?clientId=$([Uri]::EscapeDataString($client.clientId))" -Headers $headers) | ForEach-Object { $_ }) |
            Where-Object { $_.clientId -eq $client.clientId } | Select-Object -First 1
        if (-not $found) {
            Write-APIJson -Method Post -Uri "$api/clients" -Value $client
            Write-Host "CREADO: $($client.clientId)" -ForegroundColor Green
        } else {
            $current = Invoke-RestMethod -Uri "$api/clients/$($found.id)" -Headers $headers
            # Actualizar solo campos declarados; no tocar secrets, ID interno, roles ni usuarios.
            foreach ($p in $client.PSObject.Properties) {
                if ($p.Name -in @('id', 'secret', 'registrationAccessToken', 'protocolMappers', 'authenticationFlowBindingOverrides')) { continue }
                $current | Add-Member -NotePropertyName $p.Name -NotePropertyValue $p.Value -Force
            }
            $current.PSObject.Properties.Remove('secret')
            $current.PSObject.Properties.Remove('registrationAccessToken')
            $current.PSObject.Properties.Remove('protocolMappers')
            Write-APIJson -Method Put -Uri "$api/clients/$($found.id)" -Value $current
            Write-Host "ACTUALIZADO: $($client.clientId)" -ForegroundColor Green
        }
    }
}


# Synchronize client-scoped permissions (never realm-wide defaults).
$m2mFile = Join-Path $root 'infra/local/keycloak/config/imaginary-bank-m2m.json'
$m2m = Get-Content -LiteralPath $m2mFile -Raw -Encoding UTF8 | ConvertFrom-Json
$bindings = $m2m.defaultScopesByClient
$managedNames = @($bindings.PSObject.Properties | ForEach-Object { $_.Value }) 
foreach ($name in $managedNames) {
    $scope = @((Invoke-RestMethod -Uri "$api/client-scopes" -Headers $headers) | Where-Object { $_.name -ceq $name })
    if ($scope.Count -gt 1) { throw "Duplicate managed scope: $name" }
    $desired = @{ name=$name; protocol='openid-connect'; description='Imaginary Bank scoped service permission'; attributes=@{'include.in.token.scope'='true';'display.on.consent.screen'='false'} }
    if ($scope.Count -eq 0) {
        Write-APIJson -Method Post -Uri "$api/client-scopes" -Value $desired
        $scope = @((Invoke-RestMethod -Uri "$api/client-scopes" -Headers $headers) | Where-Object { $_.name -ceq $name })
    }
    if ($scope.Count -ne 1 -or $scope[0].protocol -ne 'openid-connect') { throw "Invalid managed scope: $name" }
    $scopeID = $scope[0].id
    $desired.id = $scopeID
    Write-APIJson -Method Put -Uri "$api/client-scopes/$scopeID" -Value $desired
    # No global default/optional scope grants.
    foreach ($kind in @('default','optional')) {
        $glob = @((Invoke-RestMethod -Uri "$api/default-$kind-client-scopes" -Headers $headers) | Where-Object { $_.id -eq $scopeID })
        if ($glob.Count) { Invoke-RestMethod -Method Delete -Uri "$api/default-$kind-client-scopes/$scopeID" -Headers $headers | Out-Null }
    }
    # All managed realm clients: add only intended default association, remove accidental grants.
    foreach ($cid in $expected) {
        $cl = @((Invoke-RestMethod -Uri "$api/clients?clientId=$([Uri]::EscapeDataString($cid))" -Headers $headers) | Where-Object { $_.clientId -ceq $cid })
        if ($cl.Count -ne 1) { throw "Missing managed client: $cid" }
        $clientApi = "$api/clients/$($cl[0].id)"
        $expectedScopes = $bindings.PSObject.Properties[$cid]
        $want = $null -ne $expectedScopes -and @($expectedScopes.Value) -ccontains $name
        foreach ($kind in @('default','optional')) {
            $link = @((Invoke-RestMethod -Uri "$clientApi/$kind-client-scopes" -Headers $headers) | Where-Object { $_.id -eq $scopeID })
            if ($link.Count -and ($kind -eq 'optional' -or -not $want)) {
                Invoke-RestMethod -Method Delete -Uri "$clientApi/$kind-client-scopes/$scopeID" -Headers $headers | Out-Null
            }
        }
        if ($want) {
            Invoke-RestMethod -Method Put -Uri "$clientApi/default-client-scopes/$scopeID" -Headers $headers | Out-Null
            $actual = @((Invoke-RestMethod -Uri "$clientApi/default-client-scopes" -Headers $headers) | Where-Object { $_.id -eq $scopeID })
            if ($actual.Count -ne 1) { throw "Scope link missing: $cid / $name" }
            Write-Host "PASS scope: $cid / $name" -ForegroundColor Green
        }
    }
}

# Reconcile declared protocol mappers individually. Avoid replacing unrelated mappers.
foreach ($client in @($realm.clients)) {
    $found = @((Invoke-RestMethod -Uri "$api/clients?clientId=$([Uri]::EscapeDataString($client.clientId))" -Headers $headers) | ForEach-Object { $_ }) |
        Where-Object { $_.clientId -eq $client.clientId } | Select-Object -First 1
    $mapperUrl = "$api/clients/$($found.id)/protocol-mappers/models"
    foreach ($desired in @($client.protocolMappers)) {
        $namedMappers = @((Invoke-RestMethod -Uri $mapperUrl -Headers $headers) | Where-Object { $_.name -eq $desired.name })
        if ($namedMappers.Count -gt 1) { throw "Duplicate mapper: $($desired.name)" }
        if ($namedMappers.Count -eq 0) {
            Write-APIJson -Method Post -Uri $mapperUrl -Value $desired
        } else {
            $model = $namedMappers[0]
            if ($model.protocolMapper -ne $desired.protocolMapper) { throw "Mapper type conflict: $($desired.name)" }
            $model.config = $desired.config
            $model.consentRequired = $desired.consentRequired
            Write-APIJson -Method Put -Uri "$mapperUrl/$($model.id)" -Value $model
        }
    }
}

# Create a dedicated browser flow with no cookie or conditional bypass.
# Keep AMR evidence valid within the configured realm session lifetime.
# Authentication freshness for sensitive operations is evaluated separately.

if ($mfa.referenceMaxAgeMode -ne 'realm-session-max') {
    throw 'Unsupported AMR reference max age mode'
}

$amrRealmConfig = Invoke-RestMethod `
    -Method Get `
    -Uri $api `
    -Headers $headers

$amrReferenceMaxAge = [int]$amrRealmConfig.ssoSessionMaxLifespan

if ($amrReferenceMaxAge -le 0) {
    throw 'A bounded realm session lifetime is required'
}

Write-Host "AUTHN_CONFIG AMR reference max age: $amrReferenceMaxAge seconds"

Write-Host "AUTHN_CONFIG SSO idle timeout: $($amrRealmConfig.ssoSessionIdleTimeout) seconds"
# This affects only the BFF client; the built-in browser and registration flows stay intact.
$flowsUrl = "$api/authentication/flows"
$alias = [Uri]::EscapeDataString($mfa.flowAlias)
$flow = @((Invoke-RestMethod -Uri $flowsUrl -Headers $headers) | Where-Object { $_.alias -eq $mfa.flowAlias })
if ($flow.Count -gt 1) { throw 'Duplicate MFA flow alias' }
if ($flow.Count -eq 0) {
    Write-APIJson -Method Post -Uri $flowsUrl -Value @{
        alias=$mfa.flowAlias; description='Bank browser password + OTP'; providerId='basic-flow'; topLevel=$true; builtIn=$false
    }
    $flow = @((Invoke-RestMethod -Uri $flowsUrl -Headers $headers) | Where-Object { $_.alias -eq $mfa.flowAlias })
}
if ($flow.Count -ne 1 -or $flow[0].builtIn -or -not $flow[0].topLevel -or $flow[0].providerId -ne 'basic-flow') { throw 'Unexpected MFA flow' }
$flowID = $flow[0].id
$executionsUrl = "$flowsUrl/$alias/executions"
$existing = @((Invoke-RestMethod -Uri $executionsUrl -Headers $headers) | ForEach-Object { $_ })
foreach ($execution in $existing) {
    if ($execution.authenticationFlow -or $execution.providerId -notin @($mfa.executions.provider)) { throw ("Unexpected MFA execution: provider={0}, flow={1}, requirement={2}" -f $execution.providerId, $execution.authenticationFlow, $execution.requirement) }
}
foreach ($desired in $mfa.executions) {
    $existing = @((Invoke-RestMethod -Uri $executionsUrl -Headers $headers) | ForEach-Object { $_ })
    $match = @($existing | Where-Object { $_.providerId -eq $desired.provider })
    if ($match.Count -gt 1) { throw "Duplicate authenticator: $($desired.provider)" }
    if ($match.Count -eq 0) {
        Write-APIJson -Method Post -Uri "$executionsUrl/execution" -Value @{provider=$desired.provider}
        $match = @((Invoke-RestMethod -Uri $executionsUrl -Headers $headers) | Where-Object { $_.providerId -eq $desired.provider })
    }
    if ($match.Count -ne 1) { throw 'Authenticator not created' }
    $step = $match[0]
    if ($step.requirement -ne 'REQUIRED') {
        $step.requirement = 'REQUIRED'
        Write-APIJson -Method Put -Uri $executionsUrl -Value $step
    }
    # Reference config is attached to an authenticator execution, not a user attribute.
    $ref = @{
        alias = $desired.configAlias
        config = @{
            'default.reference.value' = $desired.reference
            'default.reference.maxAge' = [string]$amrReferenceMaxAge
        }
    }
    if ($step.authenticationConfig) {
        $id = $step.authenticationConfig
        $current = Invoke-RestMethod -Uri "$api/authentication/config/$id" -Headers $headers
        $current.alias = $desired.configAlias
        $current.config = $ref.config
        Write-APIJson -Method Put -Uri "$api/authentication/config/$id" -Value $current
    } else {
        Write-APIJson -Method Post -Uri "$api/authentication/executions/$($step.id)/config" -Value $ref
    }
}
# Reconcile the declarative OTP required action for new registrations.
$otpActionUrl = "$api/authentication/required-actions/$($otpDesired.alias)"
$otpAction = Invoke-RestMethod -Uri $otpActionUrl -Headers $headers

if ($otpAction.alias -cne $otpDesired.alias) {
    throw 'Configure OTP required action missing'
}

if ($otpAction.enabled -ne $otpDesired.enabled -or
    $otpAction.defaultAction -ne $otpDesired.defaultAction) {
    # Preserve all other fields and required actions.
    $otpAction | Add-Member -NotePropertyName enabled -NotePropertyValue $otpDesired.enabled -Force
    $otpAction | Add-Member -NotePropertyName defaultAction -NotePropertyValue $otpDesired.defaultAction -Force

    Write-APIJson -Method Put -Uri $otpActionUrl -Value $otpAction
}

$actualOtp = Invoke-RestMethod -Uri $otpActionUrl -Headers $headers
if ($actualOtp.alias -cne $otpDesired.alias -or
    $actualOtp.enabled -ne $otpDesired.enabled -or
    $actualOtp.defaultAction -ne $otpDesired.defaultAction) {
    throw 'Configure OTP registration settings not persisted'
}

Write-Host 'PASS: CONFIGURE_TOTP enabled=true defaultAction=true.' -ForegroundColor Green

# Check exact order and requirements before binding the flow.
$actualSteps = @((Invoke-RestMethod -Uri $executionsUrl -Headers $headers) | Sort-Object index)
if ($actualSteps.Count -ne 2) { throw 'Unexpected MFA flow size' }
for ($i=0; $i -lt 2; $i++) {
    $step = $actualSteps[$i]
    $desired = $mfa.executions[$i]
    if ($step.providerId -ne $desired.provider -or $step.requirement -ne 'REQUIRED' -or $step.authenticationFlow -or -not $step.authenticationConfig) { throw 'MFA execution order or requirement invalid' }
    $cfg = Invoke-RestMethod -Uri "$api/authentication/config/$($step.authenticationConfig)" -Headers $headers
    if ($cfg.config.'default.reference.value' -ne $desired.reference) { throw 'MFA reference not persisted' }
    $readAge = [string]$cfg.config.'default.reference.maxAge'
    if ($readAge -match '^\*+$') {
        Write-Warning 'AMR max age masked by Keycloak; verify token renewal in regression.'
    } elseif ($readAge -ne [string]$amrReferenceMaxAge) {
        throw 'MFA reference max age not persisted'
    } else {
        Write-Host "PASS AMR max age: $($desired.reference)=$readAge seconds" -ForegroundColor Green
    }
}

$bff = @((Invoke-RestMethod -Uri "$api/clients?clientId=imaginary-bank-bff" -Headers $headers) | Where-Object { $_.clientId -eq 'imaginary-bank-bff' })
if ($bff.Count -ne 1) { throw 'BFF client missing or duplicated' }
$bffUrl = "$api/clients/$($bff[0].id)"
$currentBff = Invoke-RestMethod -Uri $bffUrl -Headers $headers
if (-not $currentBff.authenticationFlowBindingOverrides) {
    $currentBff | Add-Member -NotePropertyName authenticationFlowBindingOverrides -NotePropertyValue ([pscustomobject]@{}) -Force
}
$currentBff.authenticationFlowBindingOverrides | Add-Member -NotePropertyName browser -NotePropertyValue $flowID -Force
$currentBff.PSObject.Properties.Remove('secret')
$currentBff.PSObject.Properties.Remove('registrationAccessToken')
$currentBff.PSObject.Properties.Remove('protocolMappers')
Write-APIJson -Method Put -Uri $bffUrl -Value $currentBff
$actualBff = Invoke-RestMethod -Uri $bffUrl -Headers $headers
if ($actualBff.authenticationFlowBindingOverrides.browser -ne $flowID -or $actualBff.directAccessGrantsEnabled -or $actualBff.implicitFlowEnabled -or $actualBff.serviceAccountsEnabled) { throw 'MFA flow binding or client grant configuration invalid' }
$actualMappers = @((Invoke-RestMethod -Uri "$bffUrl/protocol-mappers/models" -Headers $headers) | ForEach-Object { $_ })
$amr = @($actualMappers | Where-Object { $_.protocolMapper -eq 'oidc-amr-mapper' })
if ($amr.Count -ne 1 -or $amr[0].name -ne 'imaginary-bank-amr' -or $amr[0].config.'access.token.claim' -ne 'true') { throw 'AMR mapper verification failed' }
if (@($actualMappers | Where-Object { $_.config.'claim.name' -eq 'amr' }).Count -gt 0) { throw 'Unexpected competing AMR claim mapper' }
Write-Host 'PASS: BFF browser flow password + OTP REQUIRED; AMR mapper enabled.' -ForegroundColor Green

$actualRealm = Invoke-RestMethod -Method Get -Uri $api -Headers $headers
foreach ($setting in @('registrationAllowed','registrationEmailAsUsername','verifyEmail','loginWithEmailAllowed','duplicateEmailsAllowed','resetPasswordAllowed','editUsernameAllowed','bruteForceProtected')) {
    $desired = $realm.PSObject.Properties[$setting]
    if ($null -ne $desired -and [bool]$actualRealm.$setting -ne [bool]$desired.Value) {
        throw "Configuración del realm no sincronizada: $setting"
    }
}
Write-Host 'PASS: ajustes de registro verificados en Keycloak.' -ForegroundColor Green

# Verificar la configuración realmente persistida en Keycloak.
foreach ($expectedClient in @($realm.clients)) {
    $found = @((Invoke-RestMethod -Uri "$api/clients?clientId=$([Uri]::EscapeDataString($expectedClient.clientId))" -Headers $headers) | ForEach-Object { $_ }) |
        Where-Object { $_.clientId -eq $expectedClient.clientId } | Select-Object -First 1
    if (-not $found) { throw "No existe cliente: $($expectedClient.clientId)" }
    $actual = Invoke-RestMethod -Uri "$api/clients/$($found.id)" -Headers $headers
    if ($actual.enabled -ne $true -or $actual.protocol -ne 'openid-connect') { throw "Cliente mal configurado: $($actual.clientId)" }
    if ($expectedClient.publicClient -eq $true) {
        if (-not $actual.publicClient -or -not $actual.standardFlowEnabled -or $actual.serviceAccountsEnabled -or
            $actual.attributes.'pkce.code.challenge.method' -ne 'S256' -or
            @($actual.redirectUris) -notcontains 'http://localhost:8080/api/v1/auth/oidc/callback') {
            throw "BFF requiere cliente publico Authorization Code + PKCE S256: $($actual.clientId)"
        }
    } else {
        if ($actual.publicClient -or $actual.standardFlowEnabled -or $actual.directAccessGrantsEnabled -or -not $actual.serviceAccountsEnabled) {
            throw "Cliente M2M mal configurado: $($actual.clientId)"
        }
    }
    $mappers = @((Invoke-RestMethod -Uri "$api/clients/$($found.id)/protocol-mappers/models" -Headers $headers) | ForEach-Object { $_ })
    if (-not @($mappers | Where-Object { $_.name -eq 'imaginary-bank-api-audience' -and $_.config.'included.custom.audience' -eq 'imaginary-bank-api' }).Count) {
        throw "No se encontro audience mapper en $($actual.clientId)"
    }
    Write-Host "PASS cliente: $($actual.clientId)" -ForegroundColor Green
}
$discovery = Invoke-RestMethod -Uri "$BaseUrl/realms/imaginary-bank/.well-known/openid-configuration"
if ($discovery.issuer -ne 'http://auth.imaginarybank.test:8180/realms/imaginary-bank') { throw "Issuer inesperado: $($discovery.issuer)" }
Write-Host 'PASS: realm, clientes, audiencia y OIDC discovery.' -ForegroundColor Green

# Archivo de secretos por servicio: no se guarda secreto en el realm JSON ni se muestra en consola.
$generated = Join-Path $root 'infra\local\keycloak\generated'
New-Item -Path $generated -ItemType Directory -Force | Out-Null
$utf8 = New-Object System.Text.UTF8Encoding($false)
$serviceMap = @{
    'imaginary-bank-identity-service' = 'identity-service.env'
    'imaginary-bank-account-service' = 'account-service.env'
    'imaginary-bank-ledger-service' = 'ledger-service.env'
    'imaginary-bank-bff-service' = 'bff-service.env'
}
foreach ($cid in $serviceMap.Keys) {
    $found = @((Invoke-RestMethod -Uri "$api/clients?clientId=$([Uri]::EscapeDataString($cid))" -Headers $headers) | ForEach-Object { $_ }) |
        Where-Object { $_.clientId -eq $cid } | Select-Object -First 1
    $secretObject = Invoke-RestMethod -Uri "$api/clients/$($found.id)/client-secret" -Headers $headers
    $secret = [string]$secretObject.value
    if ([string]::IsNullOrWhiteSpace($secret)) { throw "Keycloak no genero client secret para $cid" }
    # Un único estándar para los tres servicios. Las credenciales siguen
    # siendo distintas y se obtienen de su cliente confidencial en Keycloak.
    $lines = @(
        "OIDC_SERVICE_CLIENT_ID=$cid"
        "OIDC_SERVICE_CLIENT_SECRET=$secret"
    )

    $dest = Join-Path $generated $serviceMap[$cid]
    # UTF-8 sin BOM y LF. No imprimir secretos en consola.
    [IO.File]::WriteAllText($dest, (($lines -join "`n") + "`n"), $utf8)
    if (-not (Test-Path -LiteralPath $dest)) {
        throw "No se pudo generar $($serviceMap[$cid])"
    }
    Write-Host "Secreto guardado localmente: $($serviceMap[$cid]) (no se muestra)" -ForegroundColor Green
}
Write-Host 'IMPORTANTE: excluye infra/local/keycloak/generated/ de Git.' -ForegroundColor Yellow
Write-Host 'MFA configurado. Inicia una sesion nueva para verificar AMR real; no se modificaron las politicas Cedar.' -ForegroundColor Green
