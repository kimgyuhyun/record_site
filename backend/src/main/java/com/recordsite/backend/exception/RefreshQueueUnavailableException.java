package com.recordsite.backend.exception;

// Redis 가 응답하지 않아 전적 갱신 작업을 접수하거나 조회하지 못한 경우.
public class RefreshQueueUnavailableException extends RuntimeException {
    public RefreshQueueUnavailableException(Throwable cause) {
        super("전적 갱신 큐에 접근할 수 없음", cause);
    }
}
