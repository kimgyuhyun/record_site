package com.recordsite.backend.service;

import com.recordsite.backend.exception.TipPasswordAttemptsExceededException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.data.redis.DataRedisTest;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DataRedisTest(properties = "spring.data.redis.database=15")
class TipPasswordAttemptLimiterTest {

    private static final Long TIP_ID = 1L;

    @Autowired StringRedisTemplate redis;
    TipPasswordAttemptLimiter limiter;
    final String actorKey = UUID.randomUUID().toString();
    final String key = "tip:password-attempts:" + TIP_ID + ":" + actorKey;

    @BeforeEach
    void createLimiter() {
        limiter = new TipPasswordAttemptLimiter(redis);
    }

    @AfterEach
    void cleanUp() {
        redis.delete(key);
    }

    @Test
    @DisplayName("만료는 첫 실패에 1시간으로 정해지고 뒤의 시도로 늘어나지 않는다")
    void expiryIsFixedAtFirstFailure() {
        fail(1);
        assertThat(redis.getExpire(key)).isBetween(3590L, 3600L);

        redis.expire(key, Duration.ofSeconds(100));
        fail(9);
        assertThatThrownBy(() -> limiter.matches(TIP_ID, actorKey, () -> true))
                .isInstanceOf(TipPasswordAttemptsExceededException.class);

        assertThat(redis.opsForValue().get(key)).isEqualTo("10");
        assertThat(redis.getExpire(key)).isBetween(90L, 100L);
    }

    @Test
    @DisplayName("만료되면 다시 시도할 수 있다")
    void allowsAgainAfterExpiry() {
        fail(10);
        redis.expire(key, Duration.ZERO);

        assertThat(limiter.matches(TIP_ID, actorKey, () -> true)).isTrue();
    }

    @Test
    @DisplayName("맞히면 그 시도만 되돌리고 만료 시각은 그대로 둔다")
    void successRestoresOnlyItsOwnAttempt() {
        fail(3);
        redis.expire(key, Duration.ofSeconds(100));

        assertThat(limiter.matches(TIP_ID, actorKey, () -> true)).isTrue();

        assertThat(redis.opsForValue().get(key)).isEqualTo("3");
        assertThat(redis.getExpire(key)).isBetween(90L, 100L);
    }

    @Test
    @DisplayName("비교하는 사이 횟수가 만료돼도 만료 없는 키를 만들지 않는다")
    void releaseAfterExpiryLeavesNoKey() {
        assertThat(limiter.matches(TIP_ID, actorKey, () -> redis.delete(key))).isTrue();

        assertThat(redis.hasKey(key)).isFalse();
    }

    @Test
    @DisplayName("Redis 가 명령을 오류로 거절하면 통과시키지 않고 예외를 올린다")
    void commandErrorIsNotSkipped() {
        redis.opsForList().leftPush(key, "x");

        assertThatThrownBy(() -> limiter.matches(TIP_ID, actorKey, () -> true))
                .isInstanceOf(DataAccessException.class);
    }

    private void fail(int times) {
        for (int i = 0; i < times; i++) {
            assertThat(limiter.matches(TIP_ID, actorKey, () -> false)).isFalse();
        }
    }
}
