package com.recordsite.backend.service;

import com.recordsite.backend.dto.RefreshJobDto;
import com.recordsite.backend.exception.RefreshQueueUnavailableException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.connection.RedisListCommands.Direction;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * 전적 갱신 작업의 큐·중복 락·진행 상태를 Redis 로 관리한다.
 *
 * 키 구성:
 *  - refresh:lock:{puuid}  진행 중(및 직후 쿨다운) 표시. 값은 jobId. EX 로 중복 갱신 차단 + 워커 사망 시 자동 해제.
 *  - refresh:queue         대기 jobId 리스트. LPUSH 로 넣고 BLMOVE 로 처리 목록에 옮긴다.
 *  - refresh:processing    처리 중 jobId 리스트. 종료 상태 기록 후 삭제하며 중단 시 복구한다.
 *  - job:{jobId}           status/total/done/puuid/attempts 해시. TTL 로 자연 소멸.
 *
 * Riot 호출·DB 저장은 하지 않는다(수집은 MatchService 담당). 여기는 "작업의 상태"만 다룬다.
 */
@Service
public class RefreshJobStore {

    public static final String QUEUE_KEY = "refresh:queue";
    public static final String PROCESSING_KEY = "refresh:processing";

    private static final String STATUS_PENDING = "PENDING";
    // Redis Lua는 중간 오류를 롤백하지 않는다. 쓰기 전에 키 타입·충돌을 확인하고 TTL은 생성자에서 검증한다.
    private static final DefaultRedisScript<List> SUBMIT = new DefaultRedisScript<>("""
            local owner = redis.call('GET', KEYS[1])
            if owner then
                local key = 'job:' .. owner
                if redis.call('PTTL', key) > 0 then
                    local job = redis.call('HMGET', key, 'puuid', 'status', 'total', 'done')
                    if job[1] == ARGV[1] and job[2] and job[3] and job[4] then
                        return {owner, job[2], job[3], job[4]}
                    end
                end
            end
            local queue = redis.call('TYPE', KEYS[3]).ok
            if queue ~= 'none' and queue ~= 'list' then
                return redis.error_reply('Invalid refresh queue type')
            end
            if redis.call('EXISTS', KEYS[2]) == 1 then
                return redis.error_reply('Refresh job already exists')
            end
            redis.call('HSET', KEYS[2], 'puuid', ARGV[1], 'status', 'PENDING', 'total', 0, 'done', 0)
            redis.call('EXPIRE', KEYS[2], ARGV[3])
            redis.call('SET', KEYS[1], ARGV[2], 'EX', ARGV[3])
            redis.call('LPUSH', KEYS[3], ARGV[2])
            return {ARGV[2], 'PENDING', '0', '0'}
            """, List.class);

    // 단일 Redis에서 보관 중인 puuid로 락을 찾고, 상태 전이와 소유권 검사를 같은 스크립트에서 처리한다.
    private static final DefaultRedisScript<String> UPDATE = new DefaultRedisScript<>("""
            local key = KEYS[1]
            if redis.call('PTTL', key) <= 0 then return nil end
            local job = redis.call('HMGET', key, 'puuid', 'status')
            if not job[1] then return nil end
            local lock = 'refresh:lock:' .. job[1]
            if redis.call('GET', lock) ~= ARGV[1] then return nil end

            local action = ARGV[2]
            if action == 'PROCESSING' then
                if job[2] ~= 'PENDING' then return nil end
                redis.call('HINCRBY', key, 'attempts', 1)
            elseif job[2] ~= 'PROCESSING' then
                return nil
            end

            if action == 'done' then
                redis.call('HINCRBY', key, 'done', 1)
            elseif action == 'total' then
                redis.call('HSET', key, 'total', ARGV[5])
            else
                redis.call('HSET', key, 'status', action)
            end
            redis.call('EXPIRE', key, ARGV[3])
            if action == 'FAILED' then
                redis.call('DEL', lock)
            elseif action == 'DONE' then
                redis.call('EXPIRE', lock, ARGV[4])
            else
                redis.call('EXPIRE', lock, ARGV[3])
            end
            return job[1]
            """, String.class);

    private static final DefaultRedisScript<Long> RECOVER = new DefaultRedisScript<>("""
            local requeued = 0
            for _, id in ipairs(redis.call('LRANGE', KEYS[1], 0, -1)) do
                local key = 'job:' .. id
                local job = redis.call('HMGET', key, 'puuid', 'status', 'attempts')
                local active = job[1] and (job[2] == 'PENDING' or job[2] == 'PROCESSING')
                local lock = 'refresh:lock:' .. (job[1] or '')
                if active and redis.call('GET', lock) == id then
                    if tonumber(job[3] or 0) < tonumber(ARGV[2]) then
                        redis.call('HSET', key, 'status', 'PENDING', 'total', 0, 'done', 0)
                        redis.call('EXPIRE', key, ARGV[1])
                        redis.call('EXPIRE', lock, ARGV[1])
                        redis.call('RPUSH', KEYS[2], id)
                        requeued = requeued + 1
                    else
                        redis.call('HSET', key, 'status', 'FAILED')
                        redis.call('EXPIRE', key, ARGV[1])
                        redis.call('DEL', lock)
                    end
                end
            end
            redis.call('DEL', KEYS[1])
            return requeued
            """, Long.class);

    private final StringRedisTemplate redis;
    private final String cooldown;
    private final String jobTtl;
    private final String maxAttempts;

    public RefreshJobStore(
            StringRedisTemplate redis,
            @Value("${riot.refresh.lock-ttl-seconds:120}") int cooldownSeconds,
            @Value("${riot.refresh.job-ttl-seconds:600}") int jobTtlSeconds,
            @Value("${riot.refresh.max-attempts:3}") int maxAttempts) {
        if (cooldownSeconds <= 0 || jobTtlSeconds < cooldownSeconds) {
            throw new IllegalArgumentException("작업 TTL은 양수인 쿨다운 이상이어야 합니다");
        }
        if (maxAttempts <= 0) {
            throw new IllegalArgumentException("최대 처리 시도 횟수는 양수여야 합니다");
        }
        this.redis = redis;
        this.cooldown = String.valueOf(cooldownSeconds);
        this.jobTtl = String.valueOf(jobTtlSeconds);
        this.maxAttempts = String.valueOf(maxAttempts);
    }

    public String claim(Duration timeout) {
        return redis.opsForList().move(QUEUE_KEY, Direction.RIGHT, PROCESSING_KEY, Direction.LEFT, timeout);
    }

    public void release(String jobId) {
        redis.opsForList().remove(PROCESSING_KEY, 1, jobId);
    }

    public long recover() {
        return redis.execute(RECOVER, List.of(PROCESSING_KEY, QUEUE_KEY), jobTtl, maxAttempts);
    }

    // 갱신 요청 접수: 락 선점에 성공하면 새 잡을 만들어 큐에 넣고, 이미 진행 중(쿨다운 포함)이면 그 잡 상태를 그대로 돌려준다.
    public RefreshJobDto submit(String puuid) {
        String jobId = UUID.randomUUID().toString();
        List<?> result = orUnavailable(() -> redis.execute(SUBMIT,
                List.of(lockKey(puuid), jobKey(jobId), QUEUE_KEY), puuid, jobId, jobTtl));
        return new RefreshJobDto(result.get(0).toString(), result.get(1).toString(),
                parseInt(result.get(2)), parseInt(result.get(3)));
    }

    public RefreshJobDto find(String jobId) {
        Map<Object, Object> hash = orUnavailable(() -> redis.opsForHash().entries(jobKey(jobId)));
        if (hash.isEmpty()) {
            return null;
        }
        return new RefreshJobDto(
                jobId,
                String.valueOf(hash.getOrDefault("status", STATUS_PENDING)),
                parseInt(hash.get("total")),
                parseInt(hash.get("done")));
    }

    // 대기 중인 현재 소유자만 처리 대상으로 넘긴다.
    public String markProcessing(String jobId) {
        return update(jobId, "PROCESSING");
    }

    public void setTotal(String jobId, int total) {
        redis.execute(UPDATE, List.of(jobKey(jobId)), jobId, "total", jobTtl, cooldown, String.valueOf(total));
    }

    public void incrementDone(String jobId) {
        update(jobId, "done");
    }

    public void markDone(String jobId) {
        update(jobId, "DONE");
    }

    public void markFailed(String jobId) {
        update(jobId, "FAILED");
    }

    private String update(String jobId, String action) {
        return redis.execute(UPDATE, List.of(jobKey(jobId)), jobId, action, jobTtl, cooldown);
    }

    // 사용자 요청에서 Redis 연결 실패와 무응답만 구분한다. 스크립트 오류 같은 결함은 그대로 올린다.
    // 응답을 못 받은 접수는 Redis 에서 처리됐을 수 있지만, 다시 요청하면 락이 같은 작업을 돌려준다.
    private <T> T orUnavailable(Supplier<T> command) {
        try {
            return command.get();
        } catch (RedisConnectionFailureException | QueryTimeoutException e) {
            throw new RefreshQueueUnavailableException(e);
        }
    }

    private int parseInt(Object value) {
        try {
            return value == null ? 0 : Integer.parseInt(value.toString());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private String lockKey(String puuid) {
        return "refresh:lock:" + puuid;
    }

    private String jobKey(String jobId) {
        return "job:" + jobId;
    }
}
