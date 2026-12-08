-- Claim an idempotency key before doing any work (payment-service; ADR-0009).
-- The Postgres unique constraint remains the guarantee; this is the fast path that
-- stops duplicates before fraud scoring and the acquirer call.
--
-- KEYS[1]  idem:{<merchant_id>}:<idempotency_key>     hash
-- ARGV[1]  request fingerprint (hex SHA-256 of method + path + canonical body)
-- ARGV[2]  lease in ms (30000): a crashed request frees the key after the lease
-- Returns one of:
--   { 'CLAIMED' }                                         -> proceed
--   { 'IN_PROGRESS' }                                     -> 409 + Retry-After
--   { 'COMPLETED', resource_type, resource_id, http_status } -> replay the stored result
--   { 'FINGERPRINT_MISMATCH' }                            -> 422 idempotency_key_reused
if redis.call('HSETNX', KEYS[1], 'state', 'IN_PROGRESS') == 1 then
  redis.call('HSET', KEYS[1], 'fp', ARGV[1])
  redis.call('PEXPIRE', KEYS[1], tonumber(ARGV[2]))
  return { 'CLAIMED' }
end

local v = redis.call('HMGET', KEYS[1], 'state', 'fp', 'resource_type', 'resource_id', 'http_status')
if v[2] ~= ARGV[1] then
  return { 'FINGERPRINT_MISMATCH' }
end
if v[1] == 'COMPLETED' then
  return { 'COMPLETED', v[3] or '', v[4] or '', v[5] or '' }
end
return { 'IN_PROGRESS' }
