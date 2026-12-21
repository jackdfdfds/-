-- KEYS[1] is the original minute, KEYS[2] the invocation receipt (same hash slot).
-- ARGV = minute, rpm cap, tpm cap, estimated cost, ttl seconds.
redis.replicate_commands()
if math.floor(tonumber(redis.call('TIME')[1]) / 60) ~= tonumber(ARGV[1]) then return -3 end
if redis.call('EXISTS', KEYS[2]) == 1 then return -4 end
local rpm = tonumber(redis.call('HGET', KEYS[1], 'rpm') or '0')
local tpm = tonumber(redis.call('HGET', KEYS[1], 'tpm') or '0')
if rpm + 1 > tonumber(ARGV[2]) then return -1 end
if tpm + tonumber(ARGV[4]) > tonumber(ARGV[3]) then return -2 end
redis.call('HINCRBY', KEYS[1], 'rpm', 1)
redis.call('HINCRBY', KEYS[1], 'tpm', ARGV[4])
redis.call('EXPIRE', KEYS[1], ARGV[5])
redis.call('SET', KEYS[2], ARGV[4], 'EX', ARGV[5])
return 1
