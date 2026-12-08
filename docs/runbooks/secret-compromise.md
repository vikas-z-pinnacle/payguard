# Secret compromise procedures

## A merchant API key leaked
1. The merchant, or ops on their behalf, revokes it in the dashboard (Developers → Revoke). Within seconds the gateway drops it from its cache (via `MerchantState.revoked_api_key_ids`), and requests signed with it get 401.
2. Create a new key and deploy it on the merchant side.
3. Review `auth.failed` events and API usage for that key id in the audit index, for the whole exposure window.

## A webhook signing secret leaked
Rotate it with an overlap (Developers → Rotate secret). PayGuard signs with both secrets for 24 h (configurable from 0 to 168 h), so the merchant can roll out the new secret without dropping webhooks.

## The gateway's internal-JWT signing key is compromised
1. Generate a new EC P-256 key pair.
2. In the secrets manager, update `GATEWAY_JWT_PRIVATE_KEY_PEM` (gateway) and `GATEWAY_JWT_PUBLIC_KEY_PEM` (all services).
3. Rolling-restart the services first, so they accept tokens signed with the new key, then the gateway.

Tokens live 60 s, so the exposure window closes quickly.

## KMS key (merchant secrets)
KMS keys can't leak through the application: the key never leaves KMS. If IAM access was abused:
- revoke the role session;
- rotate the KMS key (automatic yearly rotation keeps old key versions for decryption);
- review CloudTrail `Decrypt` calls with encryption context `payguard:context`.

To migrate from the local keyring, configure both: KMS seals new secrets, and the local keys stay readable until a re-encryption pass rewrites the old blobs.

## Local development keys
`tools/dev-keys.sh --force` regenerates everything in `deploy/compose/.env`. Never reuse these keys anywhere else.
