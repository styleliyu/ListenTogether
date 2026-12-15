package com.allcanlisten.room;

import java.util.function.Supplier;

import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Explicit Spring transaction boundary helper.
 * Avoids Spring AOP self-invocation pitfalls and strictly separates database commits
 * from post-commit WebSocket / Redis notifications.
 */
@Component
public class RoomTransactions {
    private final TransactionTemplate writeTx;
    private final TransactionTemplate newWriteTx;
    private final TransactionTemplate readTx;
    private final TransactionTemplate newReadTx;
    private final TransactionTemplate snapshotTx;

    public RoomTransactions(PlatformTransactionManager transactionManager) {
        this.writeTx = new TransactionTemplate(transactionManager);
        this.writeTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
        this.writeTx.setReadOnly(false);

        this.newWriteTx = new TransactionTemplate(transactionManager);
        this.newWriteTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.newWriteTx.setReadOnly(false);

        this.readTx = new TransactionTemplate(transactionManager);
        this.readTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
        this.readTx.setReadOnly(true);

        this.newReadTx = new TransactionTemplate(transactionManager);
        this.newReadTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.newReadTx.setReadOnly(true);

        this.snapshotTx = new TransactionTemplate(transactionManager);
        this.snapshotTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
        this.snapshotTx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.snapshotTx.setReadOnly(true);
    }

    public <T> T inWriteTx(Supplier<T> action) {
        return writeTx.execute(status -> action.get());
    }

    public <T> T inNewWriteTx(Supplier<T> action) {
        return newWriteTx.execute(status -> action.get());
    }

    public void runWriteTx(Runnable action) {
        writeTx.executeWithoutResult(status -> action.run());
    }

    public <T> T inReadTx(Supplier<T> action) {
        return readTx.execute(status -> action.get());
    }

    public <T> T inNewReadTx(Supplier<T> action) {
        return newReadTx.execute(status -> action.get());
    }

    public <T> T inSnapshotTx(Supplier<T> action) {
        return snapshotTx.execute(status -> action.get());
    }
}
