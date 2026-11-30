package io.github.gmshield.conversations.data;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;
import java.io.Serializable;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.hibernate.annotations.TenantId;

/**
 * {@code balance_check_value} (Story 7.6 part A, V59): written once. Hibernate fills {@code owner_id} from the owner of
 * the work and filters every query by it.
 */
@Entity(name = "BalanceCheckValue")
@Table(name = "balance_check_value")
@IdClass(BalanceCheckValueEntity.Key.class)
class BalanceCheckValueEntity {

    @Id
    @Column(name = "check_id", nullable = false, updatable = false)
    private UUID checkId;

    @Id
    @Column(name = "number", nullable = false, updatable = false)
    private int number;

    @TenantId
    @Column(name = "owner_id", nullable = false, updatable = false)
    private UUID ownerId;

    @Column(name = "name", nullable = false, updatable = false)
    private byte[] name;

    @Column(name = "verdict", nullable = false, updatable = false, length = 16)
    private String verdict;

    @Column(name = "explanation", nullable = false, updatable = false)
    private byte[] explanation;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    protected BalanceCheckValueEntity() {
        // for Hibernate
    }

    BalanceCheckValueEntity(BalanceCheckValueRow row) {
        this.checkId = row.checkId();
        this.number = row.number();
        this.ownerId = row.ownerId();
        this.name = row.name();
        this.verdict = row.verdict();
        this.explanation = row.explanation();
        this.createdAt = row.createdAt();
    }

    BalanceCheckValueRow row() {
        return new BalanceCheckValueRow(checkId, ownerId, number, name, verdict, explanation, createdAt);
    }

    /** The value's identity: its check and its number. */
    static final class Key implements Serializable {

        private static final long serialVersionUID = 1L;

        private UUID checkId;
        private int number;

        Key() {
            // for Hibernate
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Key that && Objects.equals(checkId, that.checkId) && number == that.number;
        }

        @Override
        public int hashCode() {
            return Objects.hash(checkId, number);
        }
    }
}
