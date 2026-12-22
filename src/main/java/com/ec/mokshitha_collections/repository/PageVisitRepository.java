package com.ec.mokshitha_collections.repository;

import com.ec.mokshitha_collections.entity.PageVisit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.transaction.annotation.Transactional;

public interface PageVisitRepository extends JpaRepository<PageVisit, Long> {

    /** Drops a browser's history once we learn it belongs to an admin, so the
     *  admin's own browsing from before their first login isn't counted. */
    @Modifying
    @Transactional
    @Query("DELETE FROM PageVisit v WHERE v.visitorId = :visitorId")
    int deleteByVisitorId(String visitorId);
}
