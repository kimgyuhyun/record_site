package com.recordsite.backend.exception;

// 한 팁에 비밀번호를 정해진 횟수보다 많이 틀려 더 받지 않는 경우.
// 생성자로 받는 문구는 사용자에게 그대로 노출할 목적으로 쓴 것이다.
public class TipPasswordAttemptsExceededException extends RuntimeException {
    public TipPasswordAttemptsExceededException(String userMessage) {
        super(userMessage);
    }
}
