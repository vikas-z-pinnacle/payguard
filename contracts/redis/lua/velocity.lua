-- Velocity features for one entity (card, IP, device, email) in ONE atomic call (fraud-service).
-- The current attempt is counted before the features are returned.
--
-- Counts and amounts use hourly buckets with the sliding-window-counter estimate for
-- "last 60 minutes":   current_hour + previous_hour * (1 - fraction of current hour elapsed).
-- Distinct members (e.g. distinct cards per IP) use an exact sliding window in a sorted set.
--
-- KEYS[1]  fv:{<entity>}:h     hash, fields "<epoch_hour>:c" (count) and "<epoch_hour>:a" (amount)
-- KEYS[2]  fv:{<entity>}:d     sorted set, member = related id, score = last seen (ms)
--          Both keys share the {<entity>} hash tag, so they live in one cluster slot.
-- ARGV[1]  amount in minor units of this attempt
-- ARGV[2]  related member for the distinct window ('' = skip), e.g. card fingerprint for an IP
-- ARGV[3]  distinct window in ms (600000 = 10 min for IP->cards; 86400000 = 24 h for card->IPs)
-- ARGV[4]  key TTL in seconds (90000 = 25 h)
-- ARGV[5]  cap on distinct members kept (bounds memory under attack), e.g. 1000
-- Returns  { count_last_60m_estimate, count_24h, amount_24h, distinct_in_window }
local amount     = tonumber(ARGV[1])
local member     = ARGV[2]
local window_ms  = tonumber(ARGV[3])
local ttl_s      = tonumber(ARGV[4])
local cap        = tonumber(ARGV[5])

local t = redis.call('TIME')
local now_ms = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
local hour = math.floor(now_ms / 3600000)
local elapsed_fraction = (now_ms % 3600000) / 3600000

redis.call('HINCRBY', KEYS[1], hour .. ':c', 1)
redis.call('HINCRBY', KEYS[1], hour .. ':a', amount)

local current_c, previous_c, count_24h, amount_24h = 0, 0, 0, 0
local fields = redis.call('HGETALL', KEYS[1])
for i = 1, #fields, 2 do
  local h, kind = string.match(fields[i], '^(%d+):(%a)$')
  h = tonumber(h)
  local value = tonumber(fields[i + 1])
  if h == nil or h < hour - 23 then
    redis.call('HDEL', KEYS[1], fields[i])          -- prune buckets older than 24 h
  elseif kind == 'c' then
    count_24h = count_24h + value
    if h == hour then current_c = value elseif h == hour - 1 then previous_c = value end
  else
    amount_24h = amount_24h + value
  end
end
local count_60m = math.floor(current_c + previous_c * (1 - elapsed_fraction) + 0.5)

local distinct = 0
if member ~= '' then
  redis.call('ZADD', KEYS[2], now_ms, member)
  redis.call('ZREMRANGEBYSCORE', KEYS[2], '-inf', now_ms - window_ms)
  distinct = redis.call('ZCARD', KEYS[2])
  if distinct > cap then
    redis.call('ZREMRANGEBYRANK', KEYS[2], 0, distinct - cap - 1)   -- drop the oldest
    distinct = cap
  end
  redis.call('EXPIRE', KEYS[2], ttl_s)
end
redis.call('EXPIRE', KEYS[1], ttl_s)

return { count_60m, count_24h, amount_24h, distinct }
