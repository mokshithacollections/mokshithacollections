package com.ec.mokshitha_collections.service;

import com.ec.mokshitha_collections.entity.PageVisit;
import com.ec.mokshitha_collections.repository.PageVisitRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;

/**
 * Writes page visits off the request thread (@Async), so tracking never slows
 * a page down and a DB hiccup never breaks one — failures are only logged.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class VisitTrackingService {

    private final PageVisitRepository repository;

    @Async
    public void record(String visitorId, Long userId, String path, LocalDateTime at) {
        try {
            repository.save(PageVisit.builder()
                    .visitorId(visitorId).userId(userId).path(path).visitedAt(at).build());
        } catch (Exception e) {
            log.debug("Could not record page visit: {}", e.getMessage());
        }
    }

    @Async
    public void forgetVisitor(String visitorId) {
        try {
            repository.deleteByVisitorId(visitorId);
        } catch (Exception e) {
            log.debug("Could not remove admin browser's visits: {}", e.getMessage());
        }
    }
}
