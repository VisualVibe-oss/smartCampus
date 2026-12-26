package com.example.demo.config;

import com.example.demo.security.jwt.RsaKeyLoader;
import com.example.demo.security.jwt.RsaKeyLoader.RsaKeyMaterial;
import com.example.demo.security.jwt.SmartCampusJwtClaimsValidator;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
import java.time.Clock;
import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtIssuerValidator;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;

/**
 * Configuration Spring Security JOSE / JWT RS256 (SC-186).
 *
 * <p>Active uniquement lorsque {@code smartcampus.security.jwt.enabled=true} afin d'éviter toute
 * génération silencieuse de clés ou exposition prématurée avant les missions 12 et 13.
 * Réutilise le bean {@link Clock} fourni par {@link TimeConfig}.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(JwtProperties.class)
@ConditionalOnProperty(prefix = "smartcampus.security.jwt", name = "enabled", havingValue = "true")
public class JwtConfig {

    @Bean
    public RsaKeyMaterial rsaKeyMaterial(JwtProperties properties) {
        return RsaKeyLoader.loadAndValidate(properties);
    }

    @Bean
    public JwtEncoder jwtEncoder(RsaKeyMaterial keyMaterial, JwtProperties properties) {
        RSAKey rsaKey = new RSAKey.Builder(keyMaterial.publicKey())
                .privateKey(keyMaterial.privateKey())
                .keyID(properties.trimmedKeyId())
                .algorithm(JWSAlgorithm.RS256)
                .build();
        JWKSource<SecurityContext> jwkSource = new ImmutableJWKSet<>(new JWKSet(rsaKey));
        return new NimbusJwtEncoder(jwkSource);
    }

    @Bean
    public JwtDecoder jwtDecoder(RsaKeyMaterial keyMaterial, JwtProperties properties, Clock clock) {
        return buildStrictRs256Decoder(keyMaterial.publicKey(), properties, clock);
    }

    public static JwtDecoder buildStrictRs256Decoder(
            java.security.interfaces.RSAPublicKey publicKey,
            JwtProperties properties,
            Clock clock) {
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withPublicKey(publicKey)
                .signatureAlgorithm(SignatureAlgorithm.RS256)
                .build();

        JwtTimestampValidator timestampValidator = new JwtTimestampValidator(properties.clockSkew());
        timestampValidator.setClock(clock);

        OAuth2TokenValidator<Jwt> issuerValidator = new JwtIssuerValidator(properties.trimmedIssuer());

        String expectedAudience = properties.trimmedAudience();
        OAuth2TokenValidator<Jwt> audienceValidator = new JwtClaimValidator<List<String>>(
                JwtClaimNames.AUD,
                audiences -> audiences != null && audiences.contains(expectedAudience));

        OAuth2TokenValidator<Jwt> claimsValidator =
                new SmartCampusJwtClaimsValidator(clock, properties.clockSkew());

        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                timestampValidator,
                issuerValidator,
                audienceValidator,
                claimsValidator));

        return decoder;
    }
}
