package com.hrragassistant.backend.companies.mine;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

public interface CompanyLinkRepository extends JpaRepository<CompanyLink, UUID> {

    List<CompanyLink> findByUsername(String username);

    Optional<CompanyLink> findByUsernameAndCompanyKey(String username, String companyKey);

    long deleteByUsername(String username);
}
