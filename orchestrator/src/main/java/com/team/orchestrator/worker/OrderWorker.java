package com.team.orchestrator.worker;

import com.team.orchestrator.repo.WorkerRepository;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class OrderWorker {

    private static final Logger log = LoggerFactory.getLogger(OrderWorker.class);

    private final WorkerRepository repo;
    private final OrderProcessor processor;
    private final int leaseSeconds;

    public OrderWorker(WorkerRepository repo, OrderProcessor processor,
                       @Value("${orchestrator.lease-seconds}") int leaseSeconds) {
        this.repo = repo;
        this.processor = processor;
        this.leaseSeconds = leaseSeconds;
    }

    /** После перезапуска снимаем старые блокировки и продолжаем с сохранённого состояния. */
    @PostConstruct
    void onStart() {
        repo.releaseAllLocks();
        log.info("Воркер запущен, блокировки сняты, незавершённые заказы будут подхвачены");
    }

    @Scheduled(fixedDelay = 500)
    public void tick() {
        repo.claimNext(leaseSeconds).ifPresent(processor::process);
    }
}
