package com.hrragassistant.backend.companies.mine;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

/**
 * A user's choice to add the official filings of a listed company (by LEI)
 * to a company built from their own uploaded reports. Opt-in per company.
 */
@Entity
@Table(name = "company_link", uniqueConstraints = @UniqueConstraint(columnNames = {"username", "companyKey"}))
public class CompanyLink {

    @Id
    @GeneratedValue
    private UUID id;

    @Column(nullable = false, length = 100)
    private String username;

    @Column(nullable = false, length = 80)
    private String companyKey;

    @Column(nullable = false, length = 20)
    private String lei;

    @Column(nullable = false)
    private Instant linkedAt;

    protected CompanyLink() {
    }

    public CompanyLink(String username, String companyKey, String lei) {
        this.username = username;
        this.companyKey = companyKey;
        this.lei = lei;
        this.linkedAt = Instant.now();
    }

    public UUID getId() {
        return id;
    }

    public String getUsername() {
        return username;
    }

    public String getCompanyKey() {
        return companyKey;
    }

    public String getLei() {
        return lei;
    }

    public void setLei(String lei) {
        this.lei = lei;
        this.linkedAt = Instant.now();
    }

    public Instant getLinkedAt() {
        return linkedAt;
    }
}
