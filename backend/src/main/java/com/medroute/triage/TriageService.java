package com.medroute.triage;

import com.medroute.model.Enums;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

@Service
public class TriageService {
    public static double computePriorityScore(Enums.PriorityTier tier, double waitMins) {
        Objects.requireNonNull(tier, "tier");
        if (!Double.isFinite(waitMins) || waitMins < 0.0) {
            throw new IllegalArgumentException("Wait time must be finite and non-negative");
        }
        return switch (tier) {
            case P1 -> Math.min(Double.MAX_VALUE, 1000.0 + waitMins * 30.0);
            case P2 -> Math.min(950.0, 400.0 + waitMins * 15.0);
            case P3 -> Math.min(600.0, 150.0 + waitMins * 8.0);
            case P4 -> Math.min(450.0, 50.0 + waitMins * 4.0);
        };
    }

    public List<PendingRequest> orderPendingRequests(List<PendingRequest> requests) {
        return orderPendingRequests(requests, LocalDateTime.now());
    }

    public List<PendingRequest> orderPendingRequests(List<PendingRequest> requests, LocalDateTime now) {
        Objects.requireNonNull(requests, "requests");
        Objects.requireNonNull(now, "now");
        return requests.stream()
                .sorted(Comparator
                        .comparingDouble((PendingRequest request) ->
                                computePriorityScore(request.priorityTier(),
                                        Math.max(0.0, java.time.Duration.between(request.createdAt(), now)
                                                .toMillis() / 60_000.0)))
                        .reversed()
                        .thenComparing(PendingRequest::createdAt)
                        .thenComparingLong(PendingRequest::id))
                .toList();
    }

    public boolean canPreempt(
            Enums.PriorityTier incomingTier,
            Enums.PriorityTier activeTier,
            Enums.RequestType activeType,
            Enums.UnitStatus activeUnitStatus) {
        return incomingTier == Enums.PriorityTier.P1
                && activeTier == Enums.PriorityTier.P3
                && activeType == Enums.RequestType.TRANSFER
                && activeUnitStatus == Enums.UnitStatus.EN_ROUTE_PICKUP;
    }

    public record PendingRequest(long id, Enums.PriorityTier priorityTier, LocalDateTime createdAt) {
        public PendingRequest {
            Objects.requireNonNull(priorityTier, "priorityTier");
            Objects.requireNonNull(createdAt, "createdAt");
        }
    }
}
