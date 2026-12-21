-- -1 = never dispatched. For missing usage after dispatch the reservation stays intact.
local cost = redis.call('GET', KEYS[2])
if not cost or redis.call('EXISTS', KEYS[1]) == 0 then return 0 end
local actual = tonumber(ARGV[1])
if actual == -1 then
    redis.call('HINCRBY', KEYS[1], 'rpm', -1)
    actual = 0
end
local total = redis.call('HINCRBY', KEYS[1], 'tpm', actual - tonumber(cost))
redis.call('DEL', KEYS[2])
if total > tonumber(ARGV[2]) then return 2 end
return 1
