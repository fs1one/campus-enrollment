package dev.campus.enrollment.queue.scheduler;

import dev.campus.enrollment.queue.application.SelectionQueueService;
import dev.campus.enrollment.queue.model.QueueHead;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Releases seats whose reservation deadline passed without the ticket being confirmed.
 * <p>
 * Only active in two-phase mode. Every release goes through the same CAS the worker uses, so a
 * ticket that is being confirmed at the same moment cannot be released twice.
 */
@Component
@ConditionalOnProperty(name = "enrollment.admission.two-phase", havingValue = "true")
class SelectionExpirySweeper {
    private static final Logger log = LoggerFactory.getLogger(SelectionExpirySweeper.class);
    private final SelectionQueueService service;
    private final int batch;

    SelectionExpirySweeper(SelectionQueueService service,
            @Value("${enrollment.admission.expiry-batch:100}") int batch) {
        this.service = service;
        this.batch = batch;
    }

    @Scheduled(fixedDelayString = "${enrollment.admission.expiry-sweep-ms:5000}")
    void sweep() {
        int released = 0;
        try {
            for (QueueHead head : service.dueReservations(batch)) {
                if (service.expireReservation(head.sectionId(), head.ticketNo())) {
                    released++;
                }
            }
        } catch (RuntimeException error) {
            log.warn("Reservation sweep stopped early; expired tickets stay in place for the next pass", error);
        }
        if (released > 0) {
            log.info("Released {} expired reservations", released);
        }
    }
}
