package dev.campus.enrollment.queue.scheduler;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import dev.campus.enrollment.queue.model.QueueHead;
import dev.campus.enrollment.queue.application.SelectionQueueService;
import dev.campus.enrollment.queue.application.FullSectionBatchService;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@EnableScheduling
@ConditionalOnProperty(name = "enrollment.queue.worker-enabled", matchIfMissing = true)
class SelectionQueueDispatcher {
    private static final Logger log = LoggerFactory.getLogger(SelectionQueueDispatcher.class);
    private final SelectionQueueService service;
    private final FullSectionBatchService fullSections;
    private final boolean batchFullSections;
    private final Map<Long, AtomicInteger> inFlight = new ConcurrentHashMap<>();
    /** First ticket of the segment currently being processed, per section (windowed mode). */
    private final Map<Long, Long> segmentStart = new ConcurrentHashMap<>();
    private final ThreadPoolExecutor workers;
    private final int batchSize;
    private final int sectionParallelism;
    private final long budgetNanos;
    private long nextPollAt = System.nanoTime();

    SelectionQueueDispatcher(SelectionQueueService service,FullSectionBatchService fullSections,
            @Value("${enrollment.queue.full-section-batch-enabled:false}") boolean batchFullSections,
            @Value("${enrollment.queue.worker-threads:4}") int workerThreads,
            @Value("${enrollment.queue.batch-size:16}") int batchSize,
            @Value("${enrollment.queue.batch-budget-ms:40}") long budgetMs,
            @Value("${enrollment.queue.section-parallelism:1}") int sectionParallelism) {
        this.service = service;
        this.fullSections=fullSections;this.batchFullSections=batchFullSections;
        if(workerThreads < 1 || batchSize < 1 || batchSize > 100 || budgetMs < 1 || budgetMs > 1000)
            throw new IllegalArgumentException("Invalid queue worker limits");
        if(sectionParallelism < 1 || sectionParallelism > 32)
            throw new IllegalArgumentException("section-parallelism must be between 1 and 32");
        this.batchSize = batchSize;
        this.sectionParallelism = sectionParallelism;
        this.budgetNanos = TimeUnit.MILLISECONDS.toNanos(budgetMs);
        // No extra in-memory task backlog: unprocessed work remains in MySQL.
        this.workers = new ThreadPoolExecutor(workerThreads, workerThreads, 0, TimeUnit.SECONDS,
                new SynchronousQueue<>());
    }

    @Scheduled(fixedDelayString = "${enrollment.queue.poll-ms:100}")
    void dispatch() {
        if (System.nanoTime() - nextPollAt < 0) {
            return;
        }
        Iterable<QueueHead> heads;
        try {
            heads = service.readyHeads();
        } catch (RuntimeException error) {
            nextPollAt = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            log.warn("Selection queue is temporarily unavailable; backing off before polling again", error);
            return;
        }
        for (QueueHead head : heads) {
            long sectionId = head.sectionId();
            if (!acquire(sectionId)) {
                continue;
            }
            try {
                if (sectionParallelism <= 1) {
                    workers.execute(() -> {
                        try { process(head); } finally { release(sectionId); }
                    });
                } else {
                    workers.execute(() -> {
                        try { processWindowed(sectionId); } finally { release(sectionId); }
                    });
                }
            } catch (RejectedExecutionException busy) {
                // Worker pool is momentarily full. Skip this section and keep offering the rest:
                // a hard break would starve every section that sorts after this one.
                release(sectionId);
                continue;
            }
        }
    }

    private boolean acquire(long sectionId) {
        AtomicInteger counter = inFlight.computeIfAbsent(sectionId, key -> new AtomicInteger());
        while (true) {
            int current = counter.get();
            if (current >= sectionParallelism) {
                return false;
            }
            if (counter.compareAndSet(current, current + 1)) {
                return true;
            }
        }
    }

    private void release(long sectionId) {
        AtomicInteger counter = inFlight.get(sectionId);
        if (counter != null && counter.decrementAndGet() <= 0) {
            inFlight.remove(sectionId, counter);
        }
    }

    /**
     * Sequential mode: strict FIFO from the section head. One worker owns the section.
     */
    private void process(QueueHead head) {
        long sectionId = head.sectionId();
        try {
            long started = System.nanoTime();
            for(int i=0; i<batchSize && !Thread.currentThread().isInterrupted(); i++) {
                // Each ticket has its own proxied transaction. Yield on a delayed or claimed head.
                int completed=0;
                if(batchFullSections) {
                    try{completed=fullSections.process(head);}
                    catch(org.springframework.dao.DataAccessException busy) {
                        if(!SelectionQueueService.isNowaitConflict(busy))throw busy;
                        // A later student in the batch may be locked. Roll that attempt back,
                        // then process only the actual head; never spend its retries on a later ticket.
                    }
                }
                if((completed==0 && !service.process(head)) || System.nanoTime()-started >= budgetNanos) break;
                QueueHead next = service.nextHead(sectionId);
                if(next == null) break;
                head = next;
            }
        } catch (RuntimeException error) {
            log.error("Selection ticket {}/{} did not finish normally", head.sectionId(), head.ticketNo(), error);
            try {
                service.retryAfterTransactionError(head);
            } catch (RuntimeException retryError) {
                log.warn("Could not record retry for selection ticket {}/{}; will rediscover from MySQL",
                        head.sectionId(), head.ticketNo(), retryError);
            }
        }
    }

    /**
     * Windowed parallel mode: one segment of {@code sectionParallelism} tickets at a time.
     * Tickets inside a segment run in parallel; a later segment never starts before the current
     * one is fully drained, so ordering is preserved at segment granularity instead of being lost.
     * A ticket deferred by a retry keeps its segment open, which is exactly the FIFO guarantee.
     */
    private void processWindowed(long sectionId) {
        Long head = service.headTicket(sectionId);
        long anchor = head == null ? 0L : head;
        Long remembered = segmentStart.get(sectionId);
        long start = remembered == null ? anchor : Math.max(remembered, anchor);
        // The queue can be reset out from under us (admin cleanup, restored backup, manual truncation).
        // A stale segment far ahead of the head would then look empty forever, so fall back to the head.
        if (start > anchor + 2L * sectionParallelism) {
            log.warn("Segment start {} is far ahead of head {} on section {}; realigning", start, anchor, sectionId);
            start = anchor;
        }
        segmentStart.put(sectionId, start);
        long end = start + sectionParallelism;
        long began = System.nanoTime();
        try {
            for (int i = 0; i < batchSize && !Thread.currentThread().isInterrupted(); i++) {
                if (!service.processInWindow(sectionId, start, end)) break;
                if (System.nanoTime() - began >= budgetNanos) break;
            }
            if (service.pendingInWindow(sectionId, start, end) == 0) {
                segmentStart.put(sectionId, end);
            }
        } catch (RuntimeException error) {
            // The ticket transaction rolled back, so the ticket stays PENDING and is rediscovered.
            log.warn("Windowed selection worker on section {} stopped early: {}", sectionId, error.toString());
        }
    }

    @PreDestroy
    void stop() {
        workers.shutdownNow();
    }
}
