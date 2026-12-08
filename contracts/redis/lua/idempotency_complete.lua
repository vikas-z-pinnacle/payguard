-- Record the outcome of a claimed request so retries within 24 h are replayed (ADR-0009).
--
-- KEYS[1]  idem:{<merchant_id>}:<idempotency_key>
-- ARGV[1]  request fingerprint (must match the claim)
-- ARGV[2]  resource type (payment | capture | cancel | refund | payout)
-- ARGV[3]  resource id (UUID)
-- ARGV[4]  HTTP status returned to the merchant
-- ARGV[5]  TTL in ms (86400000)
-- Returns  1 if recorded; 0 if the claim was lost (lease expired / not ours). On 0 nothing
--          is wrong: the Postgres row exists and replays fall back to the database.
local v = redis.call('HMGET', KEYS[1], 'state', 'fp')
if v[1] ~= 'IN_PROGRESS' or v[2] ~= ARGV[1] then
  return 0
end
redis.call('HSET', KEYS[1], 'state', 'COMPLETED', 'resource_type', ARGV[2], 'resource_id', ARGV[3], 'http_status', ARGV[4])
redis.call('PEXPIRE', KEYS[1], tonumber(ARGV[5]))
return 1
