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
}
