package dev.campus.enrollment.queue.dto;

import dev.campus.enrollment.queue.model.SelectionOperation;

public record AdmissionCommand(long studentId, long sectionId, SelectionOperation operation, String key) {}
