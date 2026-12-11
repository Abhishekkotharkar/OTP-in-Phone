# Security and live deployment gate

This repository contains an Android SMS gateway and a separate OTP backend. The gateway sends SMS; it does not authenticate Traceback AI accounts or manage account passwords.

## Controls in this project

- Gateway API routes other than `GET /api/info` require an API key in `X-API-Key` or `Authorization: Bearer ...`. Keys in URL query parameters are rejected.
- The Android key is generated from 256 bits of cryptographic randomness. Invalid gateway API keys are throttled per source IP. SMS sends always pass through a bounded per-minute and per-hour quota, with hard caps even if a preference is changed.
- The OTP backend requires a bearer API key, bounds request bodies, stores HMAC digests instead of plaintext OTPs, expires and consumes codes once, and limits requests by phone/IP, verification attempts by phone/IP, and repeated failed API authentication per process.
- Remote PostgreSQL connections must use `require`, `verify-ca`, or `verify-full` TLS mode.
- The backend listens on loopback. Its access logs omit query strings and request bodies. The Android API does not grant arbitrary cross-origin browser access.

## Required before production

1. Deploy the OTP backend behind an HTTPS reverse proxy. Keep port 8090 private to that proxy and do not expose the Android gateway's port 8080 directly to the public internet. If the proxy overwrites `X-Forwarded-For` and connects from loopback, set `OTP_TRUST_PROXY=true`; otherwise leave it false. Never trust forwarded headers from untrusted clients.
2. Put unique `OTP_API_KEY`, `OTP_PEPPER`, database credentials, and `GATEWAY_API_KEY` in the deployment's secret manager. Use independent random values of at least 32 characters for `OTP_API_KEY` and `OTP_PEPPER`; never use the example values or commit `.env`.
3. Regenerate the Android API key on an existing installation before production and update `GATEWAY_API_KEY` in the backend secret store. Existing installations keep their saved key until you regenerate it.
4. Use a dedicated PostgreSQL role scoped to the OTP database. Require TLS and restrict database network access to the backend host.
5. Keep the phone gateway reachable only from the backend over a private VPN or authenticated tunnel. The sample phone LAN address is not reachable from a cloud server. Keep the phone powered, online, and permitted to send SMS.
6. Traceback AI must authenticate the account before requesting or verifying a code. Its server must derive `user_id` from the authenticated session, enforce owner/account authorization, and call this service server-to-server. Never put the OTP backend key or database password in Android code, browser JavaScript, or a client request.
7. Add account password policy and password hashing in the Traceback AI authentication service, not this SMS gateway. Use a maintained password-hashing library (Argon2id preferred, or scrypt/bcrypt with current settings), per-account throttling, MFA/recovery controls, secure session cookies, and breached-password screening. Do not store or transmit Traceback passwords through this project.
8. Test with a non-production phone and account. Check missing/invalid keys, request and verification limits, expired/reused codes, SMS delivery failure, and database/TLS failures before enabling real users.

## Existing credentials

Credentials shown in screenshots or pasted into source/query editors must be considered exposed. Rotate those database and API credentials before deployment, then update the server-side secret store.

The in-process failed-auth limiter is a supplementary guard for a single backend process. Enforce edge rate limits and monitoring at the HTTPS proxy/load balancer as well; do not rely on the in-process counter for a multi-instance deployment.
