package com.recordsite.backend.config;

import com.recordsite.backend.exception.RiotApiBusyException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.net.URI;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class RiotApiClientInterceptorTest {
    private static final URI RIOT_URI = URI.create("https://kr.api.riotgames.com/test");
    private final MockClientHttpRequest request = new MockClientHttpRequest(HttpMethod.GET, RIOT_URI);
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final ClientHttpRequestExecution execution = mock(ClientHttpRequestExecution.class);

    @AfterEach
    void resetContext() {
        RequestContextHolder.resetRequestAttributes();
        registry.close();
    }

    private void userRequest() {
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(new MockHttpServletRequest()));
    }

    private RiotApiRateLimiter exhaustedLimiter() {
        RiotApiRateLimiter limiter = new RiotApiRateLimiter(18, 1);
        limiter.acquire(Long.MAX_VALUE);
        return limiter;
    }

    private MockClientHttpResponse rateLimited() {
        MockClientHttpResponse response = new MockClientHttpResponse(new byte[0], HttpStatus.TOO_MANY_REQUESTS);
        response.getHeaders().set("Retry-After", "1");
        return response;
    }

    @Test
    void userFailsImmediatelyWhenBudgetExhausted() {
        var interceptor = new RiotApiClientInterceptor(exhaustedLimiter(), registry, 500);
        assertTimeoutPreemptively(Duration.ofSeconds(2), () -> {
            userRequest();
            try {
                assertThrows(RiotApiBusyException.class, () -> interceptor.intercept(request, new byte[0], execution));
            } finally {
                RequestContextHolder.resetRequestAttributes();
            }
        });
        verifyNoInteractions(execution);
    }

    @Test
    void backgroundWaitsWhenBudgetExhausted() throws Exception {
        var interceptor = new RiotApiClientInterceptor(exhaustedLimiter(), registry, 500);
        CountDownLatch started = new CountDownLatch(1);
        FutureTask<Void> task = new FutureTask<>(() -> {
            started.countDown();
            interceptor.intercept(request, new byte[0], execution);
            return null;
        });
        Thread thread = new Thread(task);
        thread.start();
        try {
            assertTrue(started.await(1, TimeUnit.SECONDS));
            Thread.sleep(650);
            assertFalse(task.isDone());
            verifyNoInteractions(execution);
        } finally {
            task.cancel(true);
            thread.join(1000);
        }
        assertFalse(thread.isAlive());
    }

    @Test
    void userFailsBeforeLongBackoff() throws Exception {
        userRequest();
        var interceptor = new RiotApiClientInterceptor(new RiotApiRateLimiter(18, 95), registry, 500);
        var response = rateLimited();
        when(execution.execute(any(), any())).thenReturn(response);
        assertThrows(RiotApiBusyException.class, () -> interceptor.intercept(request, new byte[0], execution));
        verify(execution, times(1)).execute(any(), any());
    }

    @Test
    void userThrowsAfterAllRetries() throws Exception {
        userRequest();
        var interceptor = new RiotApiClientInterceptor(new RiotApiRateLimiter(18, 95), registry, 10_000);
        when(execution.execute(any(), any())).thenAnswer(invocation -> rateLimited());
        assertThrows(RiotApiBusyException.class, () -> interceptor.intercept(request, new byte[0], execution));
        verify(execution, times(4)).execute(any(), any());
    }

    @Test
    void backgroundReturns429AfterAllRetries() throws Exception {
        var interceptor = new RiotApiClientInterceptor(new RiotApiRateLimiter(18, 95), registry, 500);
        when(execution.execute(any(), any())).thenAnswer(invocation -> rateLimited());
        try (var response = interceptor.intercept(request, new byte[0], execution)) {
            assertEquals(HttpStatus.TOO_MANY_REQUESTS, response.getStatusCode());
        }
        verify(execution, times(4)).execute(any(), any());
    }

    @Test
    void restTemplatePropagatesBusyException() {
        userRequest();
        RestTemplate restTemplate = new RestTemplate((uri, method) -> {
            fail("HTTP request must not be created");
            return null;
        });
        restTemplate.getInterceptors().add(new RiotApiClientInterceptor(exhaustedLimiter(), registry, 500));
        assertThrows(RiotApiBusyException.class, () -> restTemplate.getForObject(RIOT_URI, String.class));
    }

    @Test
    void application429PausesOtherThreads() throws Exception {
        userRequest();
        var limiter = new RiotApiRateLimiter(18, 95);
        var interceptor = new RiotApiClientInterceptor(limiter, registry, 500);
        var response = rateLimited();
        response.getHeaders().set("Retry-After", "30");
        response.getHeaders().set("X-Rate-Limit-Type", "application");
        when(execution.execute(any(), any())).thenReturn(response);
        assertThrows(RiotApiBusyException.class, () -> interceptor.intercept(request, new byte[0], execution));
        verify(execution, times(1)).execute(any(), any());

        FutureTask<Void> other = new FutureTask<>(() -> {
            assertThrows(RiotApiBusyException.class, () -> limiter.acquire(System.currentTimeMillis() + 500));
            return null;
        });
        Thread thread = new Thread(other);
        thread.start();
        try {
            other.get(2, TimeUnit.SECONDS);
        } finally {
            other.cancel(true);
            thread.join(1000);
        }
    }

    @Test
    void methodServiceAndMissingType429DoNotPauseLimiter() throws Exception {
        userRequest();
        for (String type : new String[]{"method", "service", null}) {
            var limiter = new RiotApiRateLimiter(18, 95);
            var interceptor = new RiotApiClientInterceptor(limiter, registry, 500);
            var response = rateLimited();
            if (type != null) {
                response.getHeaders().set("X-Rate-Limit-Type", type);
            }
            when(execution.execute(any(), any())).thenReturn(response);
            assertThrows(RiotApiBusyException.class, () -> interceptor.intercept(request, new byte[0], execution));
            assertDoesNotThrow(() -> limiter.acquire(System.currentTimeMillis()));
        }
    }

    @Test
    void shorterPauseCannotReduceLongerPause() {
        var limiter = new RiotApiRateLimiter(18, 95);
        limiter.pauseFor(30_000);
        limiter.pauseFor(100);
        assertThrows(RiotApiBusyException.class, () -> limiter.acquire(System.currentTimeMillis() + 500));
    }

    @Test
    void backgroundRetriesApplication429AfterPause() throws Exception {
        var limiter = new RiotApiRateLimiter(18, 95);
        var interceptor = new RiotApiClientInterceptor(limiter, registry, 500);
        var response = rateLimited();
        response.getHeaders().set("X-Rate-Limit-Type", "Application");
        AtomicInteger calls = new AtomicInteger();
        long[] firstCall = new long[1];
        when(execution.execute(any(), any())).thenAnswer(invocation -> {
            if (calls.getAndIncrement() == 0) {
                firstCall[0] = System.currentTimeMillis();
                return response;
            }
            assertTrue(System.currentTimeMillis() - firstCall[0] >= 1000);
            return new MockClientHttpResponse(new byte[0], HttpStatus.OK);
        });
        try (var result = interceptor.intercept(request, new byte[0], execution)) {
            assertEquals(HttpStatus.OK, result.getStatusCode());
        }
        assertEquals(2, calls.get());
    }

    @Test
    void finalApplication429StillPausesLimiter() throws Exception {
        var limiter = new RiotApiRateLimiter(18, 95);
        var interceptor = new RiotApiClientInterceptor(limiter, registry, 500);
        AtomicInteger calls = new AtomicInteger();
        when(execution.execute(any(), any())).thenAnswer(invocation -> {
            var response = rateLimited();
            if (calls.incrementAndGet() == 4) {
                response.getHeaders().set("X-Rate-Limit-Type", "application");
                response.getHeaders().set("Retry-After", "30");
            }
            return response;
        });
        try (var response = interceptor.intercept(request, new byte[0], execution)) {
            assertEquals(HttpStatus.TOO_MANY_REQUESTS, response.getStatusCode());
        }
        assertEquals(4, calls.get());
        assertThrows(RiotApiBusyException.class, () -> limiter.acquire(System.currentTimeMillis() + 500));
    }
}
