package com.recordsite.backend.service;

import com.recordsite.backend.exception.TipPasswordAttemptsExceededException;
import io.lettuce.core.RedisCommandExecutionException;
import io.lettuce.core.RedisLoadingException;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * 팁 비밀번호를 틀린 횟수를 (팁, 요청자)마다 Redis 에 세어 제한한다.
 * 팁 단위로만 세면 다른 사람이 글쓴이의 수정·삭제를 막을 수 있어 요청자까지 묶는다.
 *
 * 키: tip:password-attempts:{tipId}:{actorKey}. 값은 횟수이고 첫 실패부터 WINDOW 뒤에 사라진다.
 * Redis 에 닿지 못하면 제한 없이 통과시킨다. 그동안은 nginx 의 IP 별 제한만 남는다.
 */
@Component
@RequiredArgsConstructor
public class TipPasswordAttemptLimiter {

    private static final Logger log = LoggerFactory.getLogger(TipPasswordAttemptLimiter.class);

    private static final int MAX_FAILURES = 10;
    private static final Duration WINDOW = Duration.ofHours(1);

    // 첫 시도는 값과 만료를 한 명령으로 쓴다. 이후에는 횟수만 올려 만료 시각이 밀리지 않는다.
    private static final DefaultRedisScript<Boolean> RESERVE = new DefaultRedisScript<>("""
            local used = redis.call('GET', KEYS[1])
            if not used then
                redis.call('SET', KEYS[1], 1, 'EX', ARGV[2])
                return 1
            end
            if tonumber(used) >= tonumber(ARGV[1]) then return 0 end
            redis.call('INCR', KEYS[1])
            return 1
            """, Boolean.class);

    // 그사이 만료된 키에 DECR 을 하면 만료 없는 키가 새로 생기므로 남아 있을 때만 줄인다.
    private static final DefaultRedisScript<Boolean> RELEASE = new DefaultRedisScript<>("""
            local used = redis.call('GET', KEYS[1])
            if not used then return 0 end
            if tonumber(used) <= 1 then
                redis.call('DEL', KEYS[1])
            else
                redis.call('DECR', KEYS[1])
            end
            return 1
            """, Boolean.class);

    private final StringRedisTemplate redis;

    // 비교한 뒤에 세면 동시 요청이 모두 한도 안으로 보이므로, 먼저 세고 비밀번호가 맞으면 되돌린다.
    public boolean matches(Long tipId, String actorKey, BooleanSupplier comparison) {
        String key = "tip:password-attempts:" + tipId + ":" + actorKey;
        Boolean reserved = executeOrSkip(tipId, RESERVE, key,
                String.valueOf(MAX_FAILURES), String.valueOf(WINDOW.toSeconds()));
        if (Boolean.FALSE.equals(reserved)) {
            log.warn("팁 비밀번호 시도 한도 초과: tipId={}", tipId);
            throw new TipPasswordAttemptsExceededException("비밀번호를 여러 번 잘못 입력했습니다. 최대 "
                    + WINDOW.toHours() + "시간 뒤에 다시 시도해 주세요.");
        }

        boolean matched = comparison.getAsBoolean();
        if (matched && reserved != null) {
            executeOrSkip(tipId, RELEASE, key);
        }
        return matched;
    }

    // Redis 에 닿지 못하면 null 을 돌려준다. 스크립트 오류 같은 결함은 그대로 올린다.
    private Boolean executeOrSkip(Long tipId, DefaultRedisScript<Boolean> script, String key, Object... args) {
        try {
            return redis.execute(script, List.of(key), args);
        } catch (RedisConnectionFailureException | QueryTimeoutException | RedisSystemException e) {
            if (isCommandError(e)) {
                throw e;
            }
            log.warn("Redis 에 닿지 못해 팁 비밀번호 시도 횟수를 반영하지 못함: tipId={}, 원인={}",
                    tipId, e.getClass().getSimpleName());
            return null;
        }
    }

    // 재시작 중(LOADING)은 명령 오류로 오지만 연결 실패와 같다.
    private static boolean isCommandError(DataAccessException e) {
        return e.getCause() instanceof RedisCommandExecutionException
                && !(e.getCause() instanceof RedisLoadingException);
    }
}
