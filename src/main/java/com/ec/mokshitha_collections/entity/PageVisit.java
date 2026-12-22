package com.ec.mokshitha_collections.entity;

import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDateTime;

/**
 * One storefront page view, for the admin "Visitors" report.
 *
 * Privacy: no IP address, user agent or other personal data is stored — only
 * a random per-browser id (from the {@code mc_vid} cookie), the signed-in
 * customer's id if any, the page path and the time. Admin traffic is never
 * recorded (see VisitTrackingInterceptor).
 *
 * {@code visitedAt} is stored in the shop's local time zone (app.analytics.zone,
 * default Asia/Kolkata) so "today" / per-day grouping match the shop's day even
 * when the server runs in UTC.
 */
@Entity
@Table(name = "page_visits", indexes = {
        @Index(name = "idx_visits_at", columnList = "visited_at"),
        @Index(name = "idx_visits_visitor", columnList = "visitor_id")
})
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class PageVisit {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "visit_id")
    private Long visitId;

    @Column(name = "visitor_id", nullable = false, length = 36)
    private String visitorId;

    /** Signed-in customer, or null for a guest. Plain column (no FK) so
     *  deleting a user never fails because of their visit history. */
    @Column(name = "user_id")
    private Long userId;

    @Column(name = "path", nullable = false, length = 255)
    private String path;

    @Column(name = "visited_at", nullable = false)
    private LocalDateTime visitedAt;
}
