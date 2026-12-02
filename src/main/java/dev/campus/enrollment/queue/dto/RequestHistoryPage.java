package dev.campus.enrollment.queue.dto;

import java.util.List;

import dev.campus.enrollment.queue.model.SelectionTicket;

public record RequestHistoryPage(List<SelectionTicket> items, Long nextCursor) {}
