# Debug helper: exercises registration, login, and /auth/me directly and through the gateway.
$stamp = [DateTimeOffset]::UtcNow.ToUnixTimeSeconds()
$email = "debug+$stamp@example.com"
$password = "s3cret-pass-123"

function Show-Call($label, $scriptBlock) {
    Write-Host "`n$label"
    try {
        $result = & $scriptBlock
        Write-Host "Success: $($result | ConvertTo-Json -Depth 6 -Compress)"
        return $result
    } catch {
        Write-Host "Failed: $($_.Exception.Message)"
        if ($_.Exception.Response) {
            $reader = New-Object System.IO.StreamReader($_.Exception.Response.GetResponseStream())
            Write-Host "Error Body: $($reader.ReadToEnd())"
        }
    }
}

$directRegisterBody = @{
    tenantName = "Debug Workspace $stamp"
    email = $email
    password = $password
    displayName = "Debug User"
} | ConvertTo-Json

$direct = Show-Call "Register directly (port 8081)" {
    Invoke-WebRequest -Uri http://localhost:8081/auth/register -Method POST `
        -ContentType "application/json" -Body $directRegisterBody -UseBasicParsing |
        ForEach-Object { $_.Content | ConvertFrom-Json }
}

$loginBody = @{ email = $email; password = $password } | ConvertTo-Json
$gateway = Show-Call "Login via Gateway (port 8080)" {
    Invoke-WebRequest -Uri http://localhost:8080/auth/login -Method POST `
        -ContentType "application/json" -Body $loginBody -UseBasicParsing |
        ForEach-Object { $_.Content | ConvertFrom-Json }
}

if ($gateway -and $gateway.accessToken) {
    Show-Call "GET /auth/me via Gateway" {
        Invoke-WebRequest -Uri http://localhost:8080/auth/me -Method GET `
            -Headers @{ Authorization = "Bearer $($gateway.accessToken)" } -UseBasicParsing |
            ForEach-Object { $_.Content | ConvertFrom-Json }
    } | Out-Null
} elseif ($direct -and $direct.accessToken) {
    Show-Call "GET /auth/me directly (port 8081)" {
        Invoke-WebRequest -Uri http://localhost:8081/auth/me -Method GET `
            -Headers @{ Authorization = "Bearer $($direct.accessToken)" } -UseBasicParsing |
            ForEach-Object { $_.Content | ConvertFrom-Json }
    } | Out-Null
}
