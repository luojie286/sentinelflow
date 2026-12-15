-- KEYS[1]: rpm_key, KEYS[2]: tpm_key
-- ARGV[1]: rpm_limit, ARGV[2]: tpm_limit, ARGV[3]: estimated_tokens, ARGV[4]: window_sec(60)
local cur_rpm = tonumber(redis.call('GET', KEYS[1]) or '0')
local cur_tpm = tonumber(redis.call('GET', KEYS[2]) or '0')
local est_tok = tonumber(ARGV[3])

if (cur_rpm + 1 > tonumber(ARGV[1])) or (cur_tpm + est_tok > tonumber(ARGV[2])) then
    return 0
end

local new_rpm = redis.call('INCR', KEYS[1])
if new_rpm == 1 then
    redis.call('EXPIRE', KEYS[1], tonumber(ARGV[4]))
end

local new_tpm = redis.call('INCRBY', KEYS[2], est_tok)
if new_tpm == est_tok then
    redis.call('EXPIRE', KEYS[2], tonumber(ARGV[4]))
end
return 1
