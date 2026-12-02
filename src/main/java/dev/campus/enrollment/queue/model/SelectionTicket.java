package dev.campus.enrollment.queue.model;

import java.time.Instant;

/**
 * @param resultDetail 拒绝原因的结构化明细（JSON 文本）；成功时为 null。
 *                     回答的是「我为什么没选上」——满在多少座、撞了哪门课。
 */
public record SelectionTicket(long sectionId, long ticketNo, long studentId,
        SelectionOperation operation, SelectionState state, String resultCode, String resultDetail,
        int attempts, long id, Long roundId, Instant acceptedAt) {}
