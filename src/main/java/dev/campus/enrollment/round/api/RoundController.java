package dev.campus.enrollment.round.api;

import java.util.List;
import java.util.Map;

import dev.campus.enrollment.auth.Account;
import dev.campus.enrollment.round.application.RoundService;
import dev.campus.enrollment.round.dto.RoundModels.*;
import jakarta.validation.Valid;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
public class RoundController {
    private final RoundService rounds;

    public RoundController(RoundService rounds) {
        this.rounds = rounds;
    }

    @GetMapping("/rounds")
    public List<RoundView> rounds() {
        return rounds.rounds();
    }

    @PostMapping("/admin/rounds")
    public Map<String, Long> createRound(@Valid @RequestBody RoundInput body,
            @AuthenticationPrincipal Account actor) {
        return Map.of("id", rounds.createRound(body, actor.getUsername()));
    }

    @PutMapping("/admin/rounds/{id}/enabled")
    public void enableRound(@PathVariable long id, @Valid @RequestBody Enabled body,
            @AuthenticationPrincipal Account actor) {
        rounds.enableRound(id, body.enabled(), actor.getUsername());
    }
}
