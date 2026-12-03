package com.onionsoftware.mk119.commtestsuite.db.service;

import org.junit.jupiter.api.Test;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 일괄 작업의 트랜잭션과 커밋 뒤 실행(AfterCommit). docs/BULK_ATOMICITY_PLAN.md §3.3 */
class AllOrNothingTest {

    /** 커밋·롤백만 기록하는 트랜잭션 관리자 */
    static class FakeTx extends AbstractPlatformTransactionManager {
        final List<String> log = new ArrayList<>();

        @Override
        protected Object doGetTransaction() {
            return new Object();
        }

        /** 바깥 트랜잭션이 있으면 거기에 얹힌다(REQUIRED) */
        @Override
        protected boolean isExistingTransaction(Object transaction) {
            return TransactionSynchronizationManager.isActualTransactionActive();
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) {
            log.add("begin");
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) {
            log.add("commit");
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) {
            log.add("rollback");
        }
    }

    @Test
    void outsideRunsAtOnce() {
        List<String> log = new ArrayList<>();
        AfterCommit.run(() -> log.add("now"));
        assertEquals(Arrays.asList("now"), log);
    }

    @Test
    void insideRunsAfterCommitInOrderAndOutsideTheTransaction() {
        FakeTx tm = new FakeTx();
        List<String> log = tm.log;
        String result = new AllOrNothing(tm).run(() -> {
            AfterCommit.run(() -> log.add("start A, tx=" + TransactionSynchronizationManager.isActualTransactionActive()));
            AfterCommit.run(() -> {
                log.add("start B");
                // 커밋 뒤 실행 중에 다시 부르면 바로 실행된다
                AfterCommit.run(() -> log.add("nested"));
            });
            log.add("work");
            return "done";
        });
        assertEquals("done", result);
        assertEquals(Arrays.asList("begin", "work", "commit", "start A, tx=false", "start B", "nested"), log);
        // 줄은 닫혔다
        List<String> after = new ArrayList<>();
        AfterCommit.run(() -> after.add("now"));
        assertEquals(Arrays.asList("now"), after);
    }

    @Test
    void failureRollsBackAndDropsTheQueue() {
        FakeTx tm = new FakeTx();
        List<String> log = tm.log;
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> new AllOrNothing(tm).run(() -> {
            AfterCommit.run(() -> log.add("should not run"));
            throw new IllegalStateException("bad row");
        }));
        assertEquals("bad row", e.getMessage());
        assertEquals(Arrays.asList("begin", "rollback"), log);
        List<String> after = new ArrayList<>();
        AfterCommit.run(() -> after.add("now"));
        assertEquals(Arrays.asList("now"), after);
    }

    @Test
    void aFailingRuntimeStepDoesNotStopTheRest() {
        FakeTx tm = new FakeTx();
        List<String> log = tm.log;
        new AllOrNothing(tm).run(() -> {
            AfterCommit.run(() -> {
                throw new IllegalStateException("port in use");
            });
            AfterCommit.run(() -> log.add("second"));
        });
        assertEquals(Arrays.asList("begin", "commit", "second"), log);
    }

    @Test
    void nestedRunJoinsTheOuterOne() {
        FakeTx tm = new FakeTx();
        List<String> log = tm.log;
        AllOrNothing aon = new AllOrNothing(tm);
        aon.run(() -> {
            aon.run(() -> AfterCommit.run(() -> log.add("inner")));
            log.add("outer work");
        });
        assertEquals(Arrays.asList("begin", "outer work", "commit", "inner"), log);
    }
}
