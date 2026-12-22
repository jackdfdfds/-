-- All four keys share a tenant:model hash tag. KEYS = minute, receipt, policy, active leases.
-- ARGV = minute, rpm ceiling, tpm ceiling, estimated cost, receipt TTL, concurrent ceiling.
redis.replicate_commands()
local now = tonumber(redis.call('TIME')[1])
if math.floor(now / 60) ~= tonumber(ARGV[1]) then return -3 end
if redis.call('EXISTS', KEYS[2]) == 1 then return -4 end
local limits = redis.call('HMGET', KEYS[3], 'rpm', 'tpm', 'concurrent')
local function cap(field, ceiling)
    if not field then return tonumber(ceiling) end
    local n = tonumber(field)
    if not n or n < 1 or n ~= math.floor(n) then return nil end
    return math.min(n, tonumber(ceiling))
end
local rpmLimit = cap(limits[1], ARGV[2])
local tpmLimit = cap(limits[2], ARGV[3])
local concurrent = cap(limits[3], ARGV[6])
if not rpmLimit or not tpmLimit or not concurrent then return -4 end
local rpm = tonumber(redis.call('HGET', KEYS[1], 'rpm') or '0')
local tpm = tonumber(redis.call('HGET', KEYS[1], 'tpm') or '0')
if rpm + 1 > rpmLimit then return -1 end
if tpm + tonumber(ARGV[4]) > tpmLimit then return -2 end
redis.call('ZREMRANGEBYSCORE', KEYS[4], '-inf', now)
if redis.call('ZCARD', KEYS[4]) >= concurrent then return -5 end
redis.call('HINCRBY', KEYS[1], 'rpm', 1)
redis.call('HINCRBY', KEYS[1], 'tpm', ARGV[4])
redis.call('EXPIRE', KEYS[1], ARGV[5])
redis.call('SET', KEYS[2], ARGV[4], 'EX', ARGV[5])
-- The whole request is capped at 120 s. A crashed process cannot hold a slot forever.
redis.call('ZADD', KEYS[4], now + 135, KEYS[2])
redis.call('EXPIRE', KEYS[4], 136)
return 1
