-- Grow an existing reservation to an absolute target, never charge another RPM or slot.
-- Same keys as reserve.lua. ARGV = revised estimate, configured TPM ceiling.
local target = tonumber(ARGV[1])
local reserved = tonumber(redis.call('GET', KEYS[2]) or '')
local total = tonumber(redis.call('HGET', KEYS[1], 'tpm') or '')
local expiry = tonumber(redis.call('ZSCORE', KEYS[4], KEYS[2]) or '')
-- Settled, pending or expired receipts cannot be reopened, even by a delayed retry.
if not reserved or not total or not expiry or expiry <= tonumber(redis.call('TIME')[1]) then return -4 end
if not target or target ~= math.floor(target) or target < reserved then return -4 end
if target == reserved then return 1 end
local cap = tonumber(redis.call('HGET', KEYS[3], 'tpm') or ARGV[2])
if not cap or cap < 1 or cap ~= math.floor(cap) then return -4 end
local delta = target - reserved
if total + delta > math.min(cap, tonumber(ARGV[2])) then return -2 end
redis.call('HINCRBY', KEYS[1], 'tpm', delta)
redis.call('SET', KEYS[2], ARGV[1], 'KEEPTTL')
return 1
