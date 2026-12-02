package dev.campus.enrollment.round.dto;

import java.time.Instant;

import jakarta.validation.constraints.*;

public final class RoundModels {
    private RoundModels() {}

    public record RoundInput(@NotBlank @Size(max=80) String name,
                             @NotBlank @Pattern(regexp="[A-Za-z0-9_-]{1,32}") String termCode,
                             @NotNull Instant startsAt, @NotNull Instant endsAt,
                             @NotNull Instant dropUntil, boolean enabled) {}

    public record RoundView(long id, String name, String termCode, Instant startsAt, Instant endsAt,
                            Instant dropUntil, boolean enabled, String phase) {}

    public record Enabled(@NotNull Boolean enabled) {}
}
