package com.example.demo.postgres;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.postgresql.util.PSQLException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Assertions sur les erreurs SQL PostgreSQL (SQLSTATE et nom de contrainte). */
public final class SqlViolation {

    public static final String UNIQUE_VIOLATION = "23505";
    public static final String FOREIGN_KEY_VIOLATION = "23503";
    public static final String CHECK_VIOLATION = "23514";
    public static final String EXCLUSION_VIOLATION = "23P01";
    public static final String DEADLOCK_DETECTED = "40P01";

    private SqlViolation() {
    }

    public static PSQLException rootPsql(Throwable throwable) {
        Throwable current = throwable;
        while (current != null) {
            if (current instanceof PSQLException psql) {
                return psql;
            }
            current = current.getCause();
        }
        throw new AssertionError("Aucune PSQLException dans la chaîne de causes", throwable);
    }

    public static void assertViolation(ThrowingCallable action, String sqlState, String constraint) {
        assertThatThrownBy(action).satisfies(error -> {
            PSQLException psql = rootPsql(error);
            assertThat(psql.getSQLState()).as("SQLSTATE (%s)", psql.getMessage()).isEqualTo(sqlState);
            assertThat(psql.getServerErrorMessage().getConstraint()).as("contrainte").isEqualTo(constraint);
        });
    }
}
