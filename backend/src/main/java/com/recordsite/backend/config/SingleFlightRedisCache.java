package com.recordsite.backend.config;

import org.springframework.data.redis.cache.RedisCache;
import org.springframework.data.redis.cache.RedisCacheConfiguration;
import org.springframework.data.redis.cache.RedisCacheWriter;

import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * {@code @Cacheable(sync = true)} 인 캐시가 비었을 때 한 요청만 원본을 조회하고 나머지는 그 결과를 기다린다.
 *  - RedisCache 의 기본 구현은 sync = true 여도 락을 잡지 않아 동시 요청이 모두 원본을 조회한다.
 *  - Spring Data Redis 의 lockingRedisCacheWriter 는 쓰지 않는다. 대기자가 일정 간격으로 자면서 락을 확인하고
 *    한 명씩 통과하므로, 원본 조회가 짧으면 중복 조회보다 응답이 더 늦어진다.
 *  - 락은 이 인스턴스 안에서만 유효하다. 인스턴스를 늘리면 인스턴스마다 한 번씩 조회한다.
 */
class SingleFlightRedisCache extends RedisCache {

    // 원본 조회가 멈췄을 때 뒤의 요청이 한 줄로 계속 쌓이지 않게 한다. 넘기면 기다리지 않고 직접 조회한다.
    static final Duration MAX_WAIT = Duration.ofSeconds(2);

    private final ReentrantLock lock = new ReentrantLock();

    SingleFlightRedisCache(String name, RedisCacheWriter cacheWriter, RedisCacheConfiguration cacheConfiguration) {
        super(name, cacheWriter, cacheConfiguration);
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T get(Object key, Callable<T> valueLoader) {
        ValueWrapper cached = get(key);
        if (cached != null) {
            return (T) cached.get();
        }
        boolean locked = tryLock();
        try {
            // 기다리는 동안 다른 요청이 채웠으면 super 가 그 값을 돌려주고 valueLoader 를 부르지 않는다.
            return super.get(key, valueLoader);
        } finally {
            if (locked) {
                lock.unlock();
            }
        }
    }

    private boolean tryLock() {
        try {
            return lock.tryLock(MAX_WAIT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
