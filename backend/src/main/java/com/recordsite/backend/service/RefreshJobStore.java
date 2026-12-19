package com.recordsite.backend.service;

import com.recordsite.backend.dto.RefreshJobDto;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 전적 갱신 작업의 큐·중복 락·진행 상태를 Redis 로 관리한다.
 *
 * 키 구성:
 *  - refresh:lock:{puuid}  진행 중(및 직후 쿨다운) 표시. 값은 jobId. EX 로 중복 갱신 차단 + 워커 사망 시 자동 해제.
 *  - refresh:queue         대기 jobId 리스트. LPUSH 로 넣고 워커가 BRPOP 으로 꺼낸다.
 *  - job:{jobId}           status/total/done/puuid 해시. TTL 로 폴링 종료 후 자연 소멸.
 *
 * Riot 호출·DB 저장은 하지 않는다(수집은 MatchService 담당). 여기는 "작업의 상태"만 다룬다.
 */
@Service
public class RefreshJobStore {

    public static final String QUEUE_KEY = "refresh:queue";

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
            redis.call('SET', KEYS[1], ARGV[2], 'EX', ARGV[4])
            redis.call('LPUSH', KEYS[3], ARGV[2])
            return {ARGV[2], 'PENDING', '0', '0'}
            """, List.class);

    private static final DefaultRedisScript<Long> UPDATE = new DefaultRedisScript<>("""
            if redis.call('PTTL', KEYS[1]) <= 0 then return 0 end
            if ARGV[1] == 'done' then
                return redis.call('HINCRBY', KEYS[1], 'done', 1)
            end
            return redis.call('HSET', KEYS[1], ARGV[1], ARGV[2])
            """, Long.class);

    // 락 값이 내 jobId 와 같을 때만 삭제(다른 갱신의 락을 건드리지 않는 compare-and-delete).
    private static final DefaultRedisScript<Long> RELEASE_IF_MINE = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class);

    private final StringRedisTemplate redis;
    private final String lockTtl;
    private final String jobTtl;

    public RefreshJobStore(
            StringRedisTemplate redis,
            @Value("${riot.refresh.lock-ttl-seconds:120}") int lockTtlSeconds,
            @Value("${riot.refresh.job-ttl-seconds:600}") int jobTtlSeconds) {
        if (lockTtlSeconds <= 0 || jobTtlSeconds <= 0) {
            throw new IllegalArgumentException("갱신 TTL은 양수여야 합니다");
        }
        this.redis = redis;
        this.lockTtl = String.valueOf(lockTtlSeconds);
        this.jobTtl = String.valueOf(jobTtlSeconds);
    }

    // 갱신 요청 접수: 락 선점에 성공하면 새 잡을 만들어 큐에 넣고, 이미 진행 중(쿨다운 포함)이면 그 잡 상태를 그대로 돌려준다.
    public RefreshJobDto submit(String puuid) {
        String jobId = UUID.randomUUID().toString();
        List<?> result = redis.execute(SUBMIT, List.of(lockKey(puuid), jobKey(jobId), QUEUE_KEY),
                puuid, jobId, jobTtl, lockTtl);
        return new RefreshJobDto(result.get(0).toString(), result.get(1).toString(),
                parseInt(result.get(2)), parseInt(result.get(3)));
    }

    public RefreshJobDto find(String jobId) {
        Map<Object, Object> hash = redis.opsForHash().entries(jobKey(jobId));
        if (hash.isEmpty()) {
            return null;
        }
        return new RefreshJobDto(
                jobId,
                String.valueOf(hash.getOrDefault("status", STATUS_PENDING)),
                parseInt(hash.get("total")),
                parseInt(hash.get("done")));
    }

    public String puuidOf(String jobId) {
        Object puuid = redis.opsForHash().get(jobKey(jobId), "puuid");
        return puuid == null ? null : puuid.toString();
    }

    public void markProcessing(String jobId) {
        redis.execute(UPDATE, List.of(jobKey(jobId)), "status", "PROCESSING");
    }

    public void setTotal(String jobId, int total) {
        redis.execute(UPDATE, List.of(jobKey(jobId)), "total", String.valueOf(total));
    }

    public void incrementDone(String jobId) {
        redis.execute(UPDATE, List.of(jobKey(jobId)), "done");
    }

    public void markDone(String jobId) {
        redis.execute(UPDATE, List.of(jobKey(jobId)), "status", "DONE");
    }

    public void markFailed(String jobId) {
        redis.execute(UPDATE, List.of(jobKey(jobId)), "status", "FAILED");
    }

    public void releaseLock(String puuid, String jobId) {
        redis.execute(RELEASE_IF_MINE, List.of(lockKey(puuid)), jobId);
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
