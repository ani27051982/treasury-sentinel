# Author: Animesh Kumar Dubey
"""Service identity: callers present a short-lived Keycloak token instead of a shared secret.

Only the treasury API calls this service. It signs in with its own client (OAuth 2.0 client
credentials); the token must be meant for this service and carry the realm role "risk-caller".
"""

from __future__ import annotations

import jwt
from fastapi import HTTPException, Request

CALLER = "risk-caller"


class ServiceAuth:
    """Checks tokens. Without a key address every call is refused, never let through."""

    def __init__(self, jwks_url: str, issuer: str, audience: str) -> None:
        self.issuer = issuer
        self.audience = audience
        self.keys = jwt.PyJWKClient(jwks_url, cache_keys=True, timeout=3) if jwks_url else None

    def claims(self, authorization: str | None) -> dict:
        scheme, _, token = (authorization or "").partition(" ")
        if scheme.lower() != "bearer" or not token:
            raise HTTPException(401, "a service token is required")
        try:
            key = self.keys.get_signing_key_from_jwt(token).key
            return jwt.decode(
                token,
                key,
                algorithms=["RS256"],
                audience=self.audience,
                issuer=self.issuer,
                options={"require": ["exp", "iss", "aud"]},
            )
        except jwt.PyJWKClientConnectionError as exc:
            raise HTTPException(503, "the token keys cannot be fetched") from exc
        except jwt.PyJWTError as exc:
            raise HTTPException(401, "the service token is not valid") from exc

    def __call__(self, request: Request) -> None:
        if self.keys is None:
            raise HTTPException(503, "service sign-in is not set up")
        access = self.claims(request.headers.get("Authorization")).get("realm_access")
        if CALLER not in (access or {}).get("roles", []):
            raise HTTPException(403, f"this needs the role {CALLER}")
