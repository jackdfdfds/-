-- -1 = rejected before inference, -2 = dispatched but no trusted usage.
-- Missing usage keeps the charge, not the concurrency slot. Never refund it on a retry.
local actual = tonumber(ARGV[1])
if not actual or actual < -2 or actual ~= math.floor(actual) then return redis.error_reply('invalid cost') end
if KEYS[4] then redis.call('ZREM', KEYS[4], KEYS[2]) end
local cost = redis.call('GET', KEYS[2])
if not cost or redis.call('EXISTS', KEYS[1]) == 0 then return 0 end
if string.sub(cost, 1, 8) == 'pending:' then
    if actual < 0 then return 0 end
    cost = string.sub(cost, 9)
    redis.call('HINCRBY', KEYS[1], 'missing_usage', -1)
elseif actual == -2 then
    redis.call('SET', KEYS[2], 'pending:' .. cost, 'KEEPTTL')
    redis.call('HINCRBY', KEYS[1], 'missing_usage', 1)
    return 3
end
if actual == -1 then
    redis.call('HINCRBY', KEYS[1], 'rpm', -1)
    actual = 0
end
local total = redis.call('HINCRBY', KEYS[1], 'tpm', actual - tonumber(cost))
redis.call('DEL', KEYS[2])
local limit = tonumber(ARGV[2])
if KEYS[3] then limit = math.min(limit, tonumber(redis.call('HGET', KEYS[3], 'tpm')) or limit) end
if total > limit then return 2 end
return 1
