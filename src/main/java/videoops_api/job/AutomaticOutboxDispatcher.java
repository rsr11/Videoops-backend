package videoops_api.job;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

import java.util.Objects;

public class AutomaticOutboxDispatcher {

    private static final Logger log =
        LoggerFactory.getLogger(
            AutomaticOutboxDispatcher.class
        );

    private final OutboxDispatchService dispatcher;
    private final int batchSize;

    public AutomaticOutboxDispatcher(
            OutboxDispatchService dispatcher,
            int batchSize,
            boolean manualDispatchEnabled
    ) {
        this.dispatcher = Objects.requireNonNull(
            dispatcher
        );

        if (batchSize < 1 || batchSize > 100) {
            throw new IllegalArgumentException(
                "Dispatcher batch size must be between 1 and 100"
            );
        }

        if (manualDispatchEnabled) {
            throw new IllegalStateException(
                "Manual and automatic dispatch cannot both be enabled"
            );
        }

        this.batchSize = batchSize;

        log.info(
            "Automatic outbox dispatcher enabled, batch size={}",
            batchSize
        );
    }

    @Scheduled(
        fixedDelayString =
            "${videoops.outbox.dispatcher.poll-delay-ms:5000}",
        initialDelayString =
            "${videoops.outbox.dispatcher.initial-delay-ms:${videoops.outbox.dispatcher.poll-delay-ms:5000}}"
    )
    public void dispatchBatch() {

        int dispatched = 0;

        try {

            for (int i = 0; i < batchSize; i++) {

                // Reuse our existing claim, publish,
                // retry and completion logic.
                boolean processed =
                    dispatcher.dispatchOnce();

                if (!processed) {
                    break;
                }

                dispatched++;
            }

        } catch (RuntimeException error) {

            log.error(
                "Outbox dispatch cycle failed after {} successful events",
                dispatched,
                error
            );

            // Stop this cycle.
            // The scheduler will trigger another cycle.

        } finally {

            if (dispatched > 0) {
                log.info(
                    "Outbox dispatch cycle completed: {} events sent",
                    dispatched
                );
            }
        }
    }
}