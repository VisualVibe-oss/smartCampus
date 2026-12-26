package com.example.demo.dto;

import java.time.Instant;

public record LoginResponse(String token, String tokenType, Instant expiresAt, UserResponse user) {

    @Override
    public String toString() {
        return "LoginResponse[token=<redacted>, tokenType=" + tokenType
                + ", expiresAt=" + expiresAt
                + ", user=" + user + "]";
    }
}
