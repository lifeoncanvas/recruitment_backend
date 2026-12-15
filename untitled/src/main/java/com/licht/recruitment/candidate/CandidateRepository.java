package com.licht.recruitment.candidate;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface CandidateRepository extends JpaRepository<Candidate, Long> {
    Optional<Candidate> findByEmail(String email);
    Optional<Candidate> findByKingschatId(String kingschatId);
    List<Candidate> findByTargetSectorIgnoreCase(String targetSector);
    boolean existsByEmail(String email);
}
