-- Release a claim when the request failed BEFORE any side effect (e.g. validation of the
-- merchant's account state, database unavailable), so the merchant can retry immediately.
-- Never called after the write-ahead row is committed: from then on the key is spent.
--
-- KEYS[1]  idem:{<merchant_id>}:<idempotency_key>
-- ARGV[1]  request fingerprint (must match the claim)
-- Returns  1 if released, 0 otherwise
local v = redis.call('HMGET', KEYS[1], 'state', 'fp')
if v[1] == 'IN_PROGRESS' and v[2] == ARGV[1] then
  redis.call('DEL', KEYS[1])
  return 1
end
return 0
