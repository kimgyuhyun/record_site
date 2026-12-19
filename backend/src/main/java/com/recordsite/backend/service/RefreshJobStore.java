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

    private final StringRedisTemplate redis;
    private final String cooldown;
    private final String jobTtl;

    public RefreshJobStore(
            StringRedisTemplate redis,
            @Value("${riot.refresh.lock-ttl-seconds:120}") int cooldownSeconds,
            @Value("${riot.refresh.job-ttl-seconds:600}") int jobTtlSeconds) {
        if (cooldownSeconds <= 0 || jobTtlSeconds < cooldownSeconds) {
            throw new IllegalArgumentException("작업 TTL은 양수인 쿨다운 이상이어야 합니다");
        }
        this.redis = redis;
        this.cooldown = String.valueOf(cooldownSeconds);
        this.jobTtl = String.valueOf(jobTtlSeconds);
    }

    // 갱신 요청 접수: 락 선점에 성공하면 새 잡을 만들어 큐에 넣고, 이미 진행 중(쿨다운 포함)이면 그 잡 상태를 그대로 돌려준다.
    public RefreshJobDto submit(String puuid) {
        String jobId = UUID.randomUUID().toString();
        List<?> result = redis.execute(SUBMIT, List.of(lockKey(puuid), jobKey(jobId), QUEUE_KEY),
                puuid, jobId, jobTtl);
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
