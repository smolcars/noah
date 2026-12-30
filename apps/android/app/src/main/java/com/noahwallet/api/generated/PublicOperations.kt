// Generated from OpenAPI security by tools/generate-api.py.
package com.noahwallet.api.generated

object PublicOperations {
    val routes: Set<String> = setOf(
        "GET /",
        "GET /.well-known/lnurlp/{username}",
        "GET /.well-known/nostr.json",
        "GET /health",
        "GET /v0/getk1",
        "GET /v0/lnurlp/verify/{token}",
        "POST /v0/app_version",
        "POST /v0/auth/login",
        "POST /v0/lnurlp/report/{token}",
    )
}
