package dev.campus.enrollment.queue.application;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import dev.campus.enrollment.common.exception.EnrollmentProblem;
import dev.campus.enrollment.queue.dto.AdmissionCommand;
import dev.campus.enrollment.queue.model.SelectionTicket;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/** Bounded transient coalescing only. An in-memory entry is never an accepted receipt. */
@Component
public class AdmissionBuffer {
    private record Waiting(AdmissionCommand command,long deadline,CompletableFuture<SelectionTicket> result,AtomicBoolean released) {}
    private static final Logger log=LoggerFactory.getLogger(AdmissionBuffer.class);
    /**
     * 每个 writer 一个独立队列，按 sectionId 固定分片。
     * <p>
     * 单一共享队列时，一批 128 条会跨几百个班，按 section 分组后每组只剩 1 条，批量合并失效；
     * 分片后同一个班永远进同一个队列，批次内天然成组，合并收益不再随班数增加而消失。
     */
    private final ArrayBlockingQueue<Waiting>[] shards;
    private final Semaphore slots;
    private final List<Thread> writers=new ArrayList<>();
    private final BatchAdmissionService service;
    private final int writerCount;
    private final int batchSize;
    private final long flushNanos,maxWaitNanos;
    private final MeterRegistry metrics;
    private final DistributionSummary batchSizes;
    private volatile boolean running=true;

    @SuppressWarnings("unchecked")
    public AdmissionBuffer(BatchAdmissionService service,MeterRegistry metrics,
            @Value("${enrollment.admission.capacity:2048}") int capacity,
            @Value("${enrollment.admission.writers:2}") int writerCount,
            @Value("${enrollment.admission.batch-size:128}") int batchSize,
            @Value("${enrollment.admission.flush-ms:3}") long flushMs,
            @Value("${enrollment.admission.max-wait-ms:2000}") long maxWaitMs) {
        if(capacity<1 || capacity>100000 || writerCount<1 || writerCount>32 || batchSize<1 || batchSize>512
                || flushMs<0 || flushMs>50 || maxWaitMs<100 || maxWaitMs>5000)
            throw new IllegalArgumentException("Invalid bounded admission settings");
        this.service=service;this.metrics=metrics;this.writerCount=writerCount;
        this.shards=new ArrayBlockingQueue[writerCount];
        for(int i=0;i<writerCount;i++) this.shards[i]=new ArrayBlockingQueue<>(capacity);
        this.slots=new Semaphore(capacity);this.batchSize=batchSize;
        this.flushNanos=TimeUnit.MILLISECONDS.toNanos(flushMs);this.maxWaitNanos=TimeUnit.MILLISECONDS.toNanos(maxWaitMs);
        metrics.gauge("enrollment.admission.waiting",shards,
                qs->{int total=0;for(var q:qs) total+=q.size();return total;});
        metrics.gauge("enrollment.admission.inflight",slots,s->capacity-s.availablePermits());
        batchSizes=metrics.summary("enrollment.admission.batch.size");
        for(int i=0;i<writerCount;i++) {
            final int shard=i;
            var thread=new Thread(()->run(shard),"admission-writer-"+i);thread.setDaemon(true);writers.add(thread);thread.start();
        }
    }

    /** 固定分片：同一个教学班永远路由到同一个 writer，批次内才能合并。 */
    private int shardFor(long sectionId) {
        return (int)Math.floorMod(sectionId,(long)writerCount);
    }

    public synchronized CompletableFuture<SelectionTicket> submit(AdmissionCommand command) {
        SelectionQueueService.validateKey(command.key());
        var future=new CompletableFuture<SelectionTicket>();
        if(!running || !slots.tryAcquire()) {
            metrics.counter("enrollment.admission.rejected","reason","capacity").increment();
            future.completeExceptionally(busy("ADMISSION_BUSY"));return future;
        }
        var item=new Waiting(command,System.nanoTime()+maxWaitNanos,future,new AtomicBoolean());
        if(!shards[shardFor(command.sectionId())].offer(item)) complete(item,null,busy("ADMISSION_BUSY"));
        return future;
    }

    private void run(int shard) {
        var queue=shards[shard];
        while(running) {
            var batch=new ArrayList<Waiting>();
            try {
                var first=queue.poll(100,TimeUnit.MILLISECONDS);if(first==null)continue;
                batch.add(first);
                long until=System.nanoTime()+flushNanos;
                while(batch.size()<batchSize) {
                    queue.drainTo(batch,batchSize-batch.size());
                    long remaining=until-System.nanoTime();if(batch.size()==batchSize || remaining<=0)break;
                    var next=queue.poll(remaining,TimeUnit.NANOSECONDS);if(next!=null)batch.add(next);
                }
                var grouped=new LinkedHashMap<Long,List<Waiting>>();
                for(var item:batch) {
                    if(System.nanoTime()>=item.deadline()) complete(item,null,busy("ADMISSION_EXPIRED"));
                    else grouped.computeIfAbsent(item.command().sectionId(),key->new ArrayList<>()).add(item);
                }
                for(var group:grouped.entrySet()) persist(group.getKey(),group.getValue());
            } catch(InterruptedException stopped) {
                batch.forEach(item->complete(item,null,busy("ADMISSION_STOPPING")));
                Thread.currentThread().interrupt();break;
            } catch(RuntimeException error) {
                batch.forEach(item->complete(item,null,busy("ADMISSION_UNCONFIRMED")));
                log.error("Unexpected admission dispatcher error",error);
            }
        }
    }

    private void persist(long section,List<Waiting> items) {
        var active=new ArrayList<Waiting>();
        for(var item:items) {
            if(System.nanoTime()>=item.deadline())complete(item,null,busy("ADMISSION_EXPIRED"));else active.add(item);
        }
        if(active.isEmpty())return;
        batchSizes.record(active.size());
        long started=System.nanoTime();
        try {
            var outcomes=service.submit(section,active.stream().map(Waiting::command).toList());
            // The transactional proxy has committed before it returns these receipts.
            for(int i=0;i<active.size();i++)complete(active.get(i),outcomes.get(i).ticket(),outcomes.get(i).error());
            metrics.timer("enrollment.admission.commit").record(System.nanoTime()-started,TimeUnit.NANOSECONDS);
        } catch(RuntimeException failure) {
            metrics.counter("enrollment.admission.batch.failures").increment();
            log.warn("Admission batch could not confirm commit; clients must retain request keys: {}",failure.getClass().getSimpleName());
            active.forEach(item->complete(item,null,busy("DATABASE_BUSY")));
        }
    }

    private void complete(Waiting item,SelectionTicket ticket,Throwable error) {
        if(!item.released().compareAndSet(false,true))return;
        slots.release();
        if(error==null)item.result().complete(ticket);else item.result().completeExceptionally(error);
    }

    private static EnrollmentProblem busy(String code) {
        return new EnrollmentProblem(HttpStatus.SERVICE_UNAVAILABLE,code,"受理服务暂忙，尚未确认结果，请保留原请求键稍后重试");
    }

    @PreDestroy
    void stop() {
        synchronized(this){running=false;}
        writers.forEach(Thread::interrupt);
        for(var writer:writers) {
            try{writer.join(3000);}catch(InterruptedException interrupted){Thread.currentThread().interrupt();break;}
        }
        var abandoned=new ArrayList<Waiting>();
        for(var queue:shards) queue.drainTo(abandoned);
        abandoned.forEach(item->complete(item,null,busy("ADMISSION_STOPPING")));
    }
}
