package com.example.demo;

import com.example.demo.entity.AuthSession;
import com.example.demo.entity.AuthSessionType;
import com.example.demo.entity.RefreshToken;
import com.example.demo.entity.RefreshTokenFamily;
import com.example.demo.entity.Role;
import com.example.demo.entity.User;
import com.example.demo.exception.UnauthorizedException;
import com.example.demo.repository.AuthSessionRepository;
import com.example.demo.repository.LoginAttemptRepository;
import com.example.demo.repository.RefreshTokenFamilyRepository;
import com.example.demo.repository.RefreshTokenRepository;
import com.example.demo.repository.UserRepository;
import com.example.demo.security.refresh.GeneratedRefreshToken;
import com.example.demo.security.refresh.IssuedRefreshTokenSession;
import com.example.demo.security.refresh.RefreshTokenGenerator;
import com.example.demo.security.refresh.RefreshTokenPersistenceService;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tests unitaires et d'intégration H2 de la persistance des Refresh Tokens (SC-187).
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:smartcampus-refresh-tokens-test;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa",
        "spring.datasource.password="
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class RefreshTokenPersistenceTests {

    private static final Instant INITIAL_INSTANT = Instant.parse("2026-12-26T14:00:00Z");

    @TestConfiguration
    static class ClockTestConfig {
        @Bean
        @Primary
        MutableClock mutableClock() {
            return new MutableClock(INITIAL_INSTANT);
        }
    }

    @Autowired MockMvc mvc;
    @Autowired RefreshTokenGenerator generator;
    @Autowired RefreshTokenPersistenceService persistenceService;
    @Autowired AuthSessionRepository authSessionRepository;
    @Autowired RefreshTokenFamilyRepository familyRepository;
    @Autowired RefreshTokenRepository refreshTokenRepository;
    @Autowired LoginAttemptRepository loginAttemptRepository;
    @Autowired UserRepository userRepository;
    @Autowired PasswordEncoder passwordEncoder;
    @Autowired MutableClock mutableClock;

    private SecurityTestSupport security;

    @BeforeEach
    void resetDatabase() {
        mutableClock.setInstant(INITIAL_INSTANT);
        security = new SecurityTestSupport(mvc, userRepository, passwordEncoder);
        refreshTokenRepository.deleteAll();
        familyRepository.deleteAll();
        authSessionRepository.deleteAll();
        loginAttemptRepository.deleteAll();
        userRepository.deleteAll();
    }

    @Test
    void generatorProducesAtLeast256BitsOfEntropyAndRedactsToString() {
        GeneratedRefreshToken first = generator.generate();
        GeneratedRefreshToken second = generator.generate();

        assertThat(first.rawToken()).startsWith(RefreshTokenGenerator.TOKEN_PREFIX);
        assertThat(first.rawToken()).matches("^rt_[A-Za-z0-9_-]{43}$");
        String encodedPart = first.rawToken().substring(RefreshTokenGenerator.TOKEN_PREFIX.length());
        byte[] decoded = Base64.getUrlDecoder().decode(encodedPart);
        assertThat(decoded).hasSize(32); // 256 bits

        assertThat(first.tokenHash()).matches("^[0-9a-f]{64}$");
        assertThat(generator.hash(first.rawToken())).isEqualTo(first.tokenHash());
        assertThat(first.rawToken()).isNotEqualTo(second.rawToken());
        assertThat(first.tokenHash()).isNotEqualTo(second.tokenHash());
        assertThat(first.toString())
                .doesNotContain(first.rawToken())
                .doesNotContain(first.tokenHash())
                .contains("<redacted>");
    }

    @Test
    void persistsJwtSessionFamilyAndOnlySha256HashInDatabase() {
        User user = security.seedUser("refresh.h2@univ.test", "ValidPass123!", "Refresh User", Role.STUDENT, true);

        IssuedRefreshTokenSession issued = persistenceService.issueSessionAndFamily(user);

        assertThat(issued.toString()).doesNotContain(issued.rawRefreshToken()).contains("<redacted>");
        assertThat(issued.generation()).isEqualTo(1);
        assertThat(issued.expiresAt()).isEqualTo(INITIAL_INSTANT.plus(Duration.ofDays(7)));
        assertThat(issued.familyExpiresAt()).isEqualTo(INITIAL_INSTANT.plus(Duration.ofDays(30)));

        AuthSession session = authSessionRepository.findBySessionId(issued.sessionId()).orElseThrow();
        assertThat(session.getSessionType()).isEqualTo(AuthSessionType.JWT);
        assertThat(session.getTokenHash()).isNull();
        assertThat(session.getRevokedAt()).isNull();
        assertThat(session.isActiveAt(INITIAL_INSTANT)).isTrue();
        assertThat(persistenceService.isSessionActive(issued.sessionId(), user.getId())).isTrue();

        RefreshTokenFamily family = familyRepository.findById(issued.familyId()).orElseThrow();
        assertThat(family.getSessionId()).isEqualTo(issued.sessionId());
        assertThat(family.getExpiresAt()).isEqualTo(issued.familyExpiresAt());
        assertThat(family.getRevokedAt()).isNull();

        RefreshToken persisted = refreshTokenRepository.findById(issued.refreshTokenId()).orElseThrow();
        String expectedHash = generator.hash(issued.rawRefreshToken());
        assertThat(persisted.getTokenHash()).isEqualTo(expectedHash);
        assertThat(persisted.getTokenHash()).isNotEqualTo(issued.rawRefreshToken());
        assertThat(refreshTokenRepository.findByTokenHash(issued.rawRefreshToken())).isEmpty();
        assertThat(persisted.toString()).doesNotContain(persisted.getTokenHash()).contains("<redacted>");
    }

    @Test
    void tokenHashMustBeUniqueAcrossPersistedRefreshTokens() {
        User user = security.seedUser("uniq.h2@univ.test", "ValidPass123!", "Unique User", Role.STUDENT, true);
        IssuedRefreshTokenSession issued = persistenceService.issueSessionAndFamily(user);
        RefreshTokenFamily family = familyRepository.findById(issued.familyId()).orElseThrow();
        String existingHash = generator.hash(issued.rawRefreshToken());

        RefreshToken duplicate = RefreshToken.issue(
                user,
                issued.sessionId(),
                family,
                2,
                existingHash,
                INITIAL_INSTANT,
                INITIAL_INSTANT.plus(Duration.ofDays(7)),
                issued.familyExpiresAt());

        assertThatThrownBy(() -> refreshTokenRepository.saveAndFlush(duplicate))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void rotationTracksGenerationsRetainsConsumedTokensAndRevokesFamilyOnReuse() {
        User user = security.seedUser("chain.h2@univ.test", "ValidPass123!", "Chain User", Role.STAFF, true);
        IssuedRefreshTokenSession gen1 = persistenceService.issueSessionAndFamily(user);

        mutableClock.advance(Duration.ofHours(1));
        IssuedRefreshTokenSession gen2 = persistenceService.rotate(gen1.rawRefreshToken());

        mutableClock.advance(Duration.ofHours(1));
        IssuedRefreshTokenSession gen3 = persistenceService.rotate(gen2.rawRefreshToken());

        assertThat(gen2.generation()).isEqualTo(2);
        assertThat(gen3.generation()).isEqualTo(3);
        assertThat(gen2.familyId()).isEqualTo(gen1.familyId());
        assertThat(gen3.familyId()).isEqualTo(gen1.familyId());

        // Les anciens tokens consommés sont conservés pour la détection de réutilisation.
        List<RefreshToken> chain = refreshTokenRepository.findByFamily_IdOrderByGenerationAsc(gen1.familyId());
        assertThat(chain).hasSize(3);
        assertThat(chain.get(0).isConsumed()).isTrue();
        assertThat(chain.get(0).getReplacedBy()).isEqualTo(gen2.refreshTokenId());
        assertThat(chain.get(1).isConsumed()).isTrue();
        assertThat(chain.get(1).getReplacedBy()).isEqualTo(gen3.refreshTokenId());
        assertThat(chain.get(2).isConsumed()).isFalse();
        assertThat(chain.get(2).getReplacedBy()).isNull();

        // Rejeu de la génération 1 déjà consommée -> révocation persistante de toute la famille et de la session.
        mutableClock.advance(Duration.ofMinutes(5));
        assertThatThrownBy(() -> persistenceService.rotate(gen1.rawRefreshToken()))
                .isInstanceOf(UnauthorizedException.class);

        assertThat(persistenceService.isSessionActive(gen1.sessionId(), user.getId())).isFalse();
        assertThat(familyRepository.findById(gen1.familyId()).orElseThrow().isRevoked()).isTrue();
        assertThat(refreshTokenRepository.findByFamily_IdOrderByGenerationAsc(gen1.familyId()))
                .allSatisfy(token -> assertThat(token.isRevoked()).isTrue());

        // La génération 3 légitime devient immédiatement inutilisable.
        assertThatThrownBy(() -> persistenceService.rotate(gen3.rawRefreshToken()))
                .isInstanceOf(UnauthorizedException.class);
    }

    @Test
    void expiredTokenAndAbsoluteFamilyMaxLifetimeAreStrictlyEnforced() {
        User user = security.seedUser("ttl.h2@univ.test", "ValidPass123!", "TTL User", Role.STUDENT, true);

        // Token TTL = 7j, famille max = 10j.
        IssuedRefreshTokenSession gen1 = persistenceService.issueSessionAndFamily(
                user, Duration.ofDays(7), Duration.ofDays(10));
        assertThat(gen1.expiresAt()).isEqualTo(INITIAL_INSTANT.plus(Duration.ofDays(7)));
        assertThat(gen1.familyExpiresAt()).isEqualTo(INITIAL_INSTANT.plus(Duration.ofDays(10)));

        // Rotation à J+6 : le nouveau token (6+7=13j) est plafonné à la fin absolue de la famille (J+10).
        mutableClock.advance(Duration.ofDays(6));
        IssuedRefreshTokenSession gen2 = persistenceService.rotate(gen1.rawRefreshToken(), Duration.ofDays(7));
        assertThat(gen2.expiresAt()).isEqualTo(INITIAL_INSTANT.plus(Duration.ofDays(10)));
        assertThat(gen2.familyExpiresAt()).isEqualTo(INITIAL_INSTANT.plus(Duration.ofDays(10)));

        // À J+10, la durée maximale absolue de la famille est atteinte -> rotation refusée.
        mutableClock.advance(Duration.ofDays(4));
        assertThatThrownBy(() -> persistenceService.rotate(gen2.rawRefreshToken(), Duration.ofDays(7)))
                .isInstanceOf(UnauthorizedException.class);

        // Un token dont le TTL propre est dépassé avant la fin de famille est également refusé.
        IssuedRefreshTokenSession shortLived = persistenceService.issueSessionAndFamily(
                user, Duration.ofHours(1), Duration.ofDays(5));
        mutableClock.advance(Duration.ofHours(2));
        assertThatThrownBy(() -> persistenceService.rotate(shortLived.rawRefreshToken(), Duration.ofHours(1)))
                .isInstanceOf(UnauthorizedException.class);
    }
}
