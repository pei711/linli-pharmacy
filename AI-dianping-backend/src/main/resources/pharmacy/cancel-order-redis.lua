-- Apply a committed MySQL cancellation exactly once to activity admission state.
-- Restores the original sharded bucket (KEYS[5..4+N]) when bucketIdx is recorded on the reservation.
local state = redis.call('HGET', KEYS[3], 'state')
if state == 'CANCELLED' then
    return 1
end
if state ~= 'SUCCESS' or redis.call('HGET', KEYS[3], 'orderNo') ~= ARGV[2] then
    return -1
end
local restore = tonumber(ARGV[3])
if not restore or restore < 0 then
    return -1
end
if restore > 0 then
    local bucketIdx = tonumber(redis.call('HGET', KEYS[3], 'bucketIdx'))
    if bucketIdx ~= nil and #KEYS >= (5 + bucketIdx) and redis.call('EXISTS', KEYS[5 + bucketIdx]) == 1 then
        redis.call('INCRBY', KEYS[5 + bucketIdx], restore)
        if redis.call('EXISTS', KEYS[1]) == 1 then
            redis.call('INCRBY', KEYS[1], restore)
        end
    else
        if redis.call('EXISTS', KEYS[1]) ~= 1 then
            return -2
        end
        redis.call('INCRBY', KEYS[1], restore)
    end
end
if redis.call('HGET', KEYS[2], ARGV[4]) == ARGV[1] then
    redis.call('HDEL', KEYS[2], ARGV[4])
end
redis.call('HSET', KEYS[3], 'state', 'CANCELLED')
redis.call('ZREM', KEYS[4], ARGV[1])
return 1
