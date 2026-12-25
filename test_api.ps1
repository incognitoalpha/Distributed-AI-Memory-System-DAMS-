# End-to-end API helper through the gateway: register, create/read/update memory,
# retrieve, and ask the agent.
$stamp = [DateTimeOffset]::UtcNow.ToUnixTimeSeconds()
$email = "api+$stamp@example.com"
$password = "s3cret-pass-123"

# 1. Register workspace + first admin user via Gateway
$registerBody = @{
    tenantName = "API Test $stamp"
    email = $email
    password = $password
    displayName = "API Tester"
} | ConvertTo-Json
$auth = (Invoke-WebRequest -Uri http://localhost:8080/auth/register -Method POST `
    -ContentType "application/json" -Body $registerBody -UseBasicParsing).Content | ConvertFrom-Json
$token = $auth.accessToken
$headers = @{ Authorization = "Bearer $token" }
Write-Host "Registered workspace $($auth.tenant.tenantId), token obtained: $($token.Substring(0, 16))..."

# 2. Create Memory (via Gateway)
$conversationId = [guid]::NewGuid().ToString()
$body = @{
    content = "I learned about virtual threads in Java 21"
    memoryType = "SEMANTIC"
    sourceConversationId = $conversationId
    sourceSessionId = $conversationId
} | ConvertTo-Json

$response = Invoke-WebRequest -Uri http://localhost:8080/api/v1/memories -Method POST `
    -ContentType "application/json" -Body $body -Headers $headers -UseBasicParsing
$memoryId = ($response.Content | ConvertFrom-Json).memoryId
Write-Host "Create Memory Success. ID: $memoryId"

# 3. Get Memory by ID (via Gateway)
$response = Invoke-WebRequest -Uri "http://localhost:8080/api/v1/memories/$memoryId" -Method GET `
    -Headers $headers -UseBasicParsing
Write-Host "Get Memory Success: $($response.StatusCode)"

# 4. Update Memory (via Gateway)
$updateBody = @{ content = "Updated content: Virtual threads are amazing in Java 21" } | ConvertTo-Json
$response = Invoke-WebRequest -Uri "http://localhost:8080/api/v1/memories/$memoryId" -Method PUT `
    -ContentType "application/json" -Body $updateBody -Headers $headers -UseBasicParsing
Write-Host "Update Memory Success: $($response.StatusCode)"

# 5. Search Memories (Retrieval via Gateway)
Start-Sleep -Seconds 5
$retrievalBody = @{ query = "Java virtual threads"; tokenBudget = 2048 } | ConvertTo-Json
try {
    $response = Invoke-WebRequest -Uri http://localhost:8080/api/v1/retrieval -Method POST `
        -ContentType "application/json" -Body $retrievalBody -Headers $headers -UseBasicParsing
    Write-Host "Retrieval Success: $($response.Content)"
} catch {
    Write-Host "Retrieval failed: $($_.Exception.Message)"
}

# 6. Chat with Agent (via Gateway)
$agentBody = @{ message = "What do I know about Java?"; conversationId = $conversationId } | ConvertTo-Json
try {
    $response = Invoke-WebRequest -Uri http://localhost:8080/api/v1/agent/converse -Method POST `
        -ContentType "application/json" -Body $agentBody -Headers $headers -UseBasicParsing
    Write-Host "Agent Converse Success: $($response.Content)"
} catch {
    Write-Host "Agent Converse Failed: $($_.Exception.Message)"
}
