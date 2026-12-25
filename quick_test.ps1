# Quick smoke test: register/login via gateway, create a memory, then retrieve it.
$stamp = [DateTimeOffset]::UtcNow.ToUnixTimeSeconds()
$email = "quick+$stamp@example.com"
$password = "s3cret-pass-123"

Write-Host "Registering workspace via Gateway..."
$registerBody = @{
    tenantName = "Quick Test $stamp"
    email = $email
    password = $password
    displayName = "Quick Tester"
} | ConvertTo-Json
$auth = (Invoke-WebRequest -Uri http://localhost:8080/auth/register -Method POST `
    -ContentType "application/json" -Body $registerBody -UseBasicParsing).Content | ConvertFrom-Json
$token = $auth.accessToken
Write-Host "Token: $($token.Substring(0, 16))..."

$conversationId = [guid]::NewGuid().ToString()
$bodyMem = @{
    content = "I learned about virtual threads in Java 21."
    memoryType = "SEMANTIC"
    sourceConversationId = $conversationId
    sourceSessionId = $conversationId
} | ConvertTo-Json

Write-Host "Creating memory..."
$memory = (Invoke-WebRequest -Uri http://localhost:8080/api/v1/memories -Method POST `
    -ContentType "application/json" -Body $bodyMem `
    -Headers @{ Authorization = "Bearer $token" } -UseBasicParsing).Content | ConvertFrom-Json
$memoryId = $memory.memoryId
Write-Host "Memory created: $memoryId"

Write-Host "Waiting for async embedding/indexing..."
Start-Sleep -Seconds 5

$retrievalBody = @{ query = "Java virtual threads"; tokenBudget = 2048 } | ConvertTo-Json
Write-Host "Retrieving..."
$retrieval = (Invoke-WebRequest -Uri http://localhost:8080/api/v1/retrieval -Method POST `
    -ContentType "application/json" -Body $retrievalBody `
    -Headers @{ Authorization = "Bearer $token" } -UseBasicParsing).Content
Write-Host "Retrieval response: $retrieval"
