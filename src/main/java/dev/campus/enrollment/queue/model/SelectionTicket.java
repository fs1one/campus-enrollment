package dev.campus.enrollment.queue.model;

import java.time.Instant;

public record SelectionTicket(long sectionId, long ticketNo, long studentId,
        SelectionOperation operation, SelectionState state, String resultCode, int attempts,
        long id, Long roundId, Instant acceptedAt) {}
