-- Token-bucket rate limiter (api-gateway; ADR-0016). Atomic: one round trip per request.
-- Uses Redis server time, so gateway pods with skewed clocks share one consistent bucket.
--
-- KEYS[1]  rl:{<api_key_id>}:<route_class>        hash { tokens, ts }
-- ARGV[1]  capacity (burst size, tokens)
-- ARGV[2]  refill rate (tokens per second)
-- ARGV[3]  cost of this request (tokens, usually 1)
-- Returns  { allowed (1|0), tokens_remaining (floor), retry_after_ms }
local capacity = tonumber(ARGV[1])
local rate     = tonumber(ARGV[2])
local cost     = tonumber(ARGV[3])

local t = redis.call('TIME')
local now_ms = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)

local state  = redis.call('HMGET', KEYS[1], 'tokens', 'ts')
local tokens = tonumber(state[1])
local ts     = tonumber(state[2])
if tokens == nil or ts == nil then
  tokens = capacity
  ts = now_ms
end

-- Refill for the time elapsed since the last request, capped at capacity.
local elapsed = math.max(0, now_ms - ts)
tokens = math.min(capacity, tokens + (elapsed * rate / 1000))

local allowed = 0
local retry_after_ms = 0
if tokens >= cost then
  tokens = tokens - cost
  allowed = 1
else
  retry_after_ms = math.ceil((cost - tokens) * 1000 / rate)
end

redis.call('HSET', KEYS[1], 'tokens', tostring(tokens), 'ts', tostring(now_ms))
-- Expire once a full refill would have happened anyway (+1 s slack): idle buckets cost no memory.
redis.call('PEXPIRE', KEYS[1], math.ceil(capacity * 1000 / rate) + 1000)

return { allowed, math.floor(tokens), retry_after_ms }
