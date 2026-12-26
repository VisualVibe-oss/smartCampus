package com.example.demo.exception;

/**
 * Exception levée lorsqu'un Refresh Token déjà consommé ou révoqué est réutilisé,
 * ou qu'une session compromise doit être révoquée de manière persistante tout en
 * retournant une réponse HTTP 401 générique ({@code noRollbackFor}).
 */
public class RefreshTokenReuseException extends UnauthorizedException {

    public RefreshTokenReuseException(String message) {
        super(message);
    }
}
