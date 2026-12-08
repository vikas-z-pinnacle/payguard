-- Live-feed stream limit per dashboard user (ADR-0012), atomic across analytics-api pods.
-- KEYS[1] = sse:{<user_sub>}:streams   (sorted set: member = stream id, score = last heartbeat ms)
-- ARGV[1] = stream id, ARGV[2] = now (ms), ARGV[3] = max streams, ARGV[4] = stale after (ms),
-- ARGV[5] = key TTL (ms)
-- Streams whose pod died stop heart-beating and are dropped after ARGV[4] ms, so a crashed pod
-- can't lock a user out (a plain set with one TTL could, for up to 30 minutes).
-- Returns 1 if the stream may start, 0 if the user already has the maximum.
local now = tonumber(ARGV[2])
redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', now - tonumber(ARGV[4]))
if redis.call('ZSCORE', KEYS[1], ARGV[1]) then
  redis.call('ZADD', KEYS[1], now, ARGV[1])
  redis.call('PEXPIRE', KEYS[1], ARGV[5])
  return 1
end
if redis.call('ZCARD', KEYS[1]) >= tonumber(ARGV[3]) then
  return 0
end
redis.call('ZADD', KEYS[1], now, ARGV[1])
redis.call('PEXPIRE', KEYS[1], ARGV[5])
return 1
