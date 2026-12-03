package com.onionsoftware.mk119.commtestsuite.db.service;

import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.function.Supplier;

/**
 * 일괄 작업(일괄 등록·Deploy·여러 건 삭제/켜기·그룹 삭제)을 한 트랜잭션으로 묶는다. 하나라도 실패하면 아무것도 바뀌지 않는다.
 * 런타임 반영은 {@link AfterCommit} 이 커밋 뒤로 미룬다. docs/BULK_ATOMICITY_PLAN.md §3
 * <p>
 * 커밋 뒤의 실행은 트랜잭션 정리가 끝난 다음에 한다. Spring 의 afterCommit 콜백 안에서 돌리면
 * 그 안의 DB 접근이 이미 끝난 트랜잭션에 얹혀 쓰기가 커밋되지 않는다.
 */
@Component
public class AllOrNothing {
    private final TransactionTemplate tx;

    public AllOrNothing(PlatformTransactionManager transactionManager) {
        this.tx = new TransactionTemplate(transactionManager);
    }

    public <T> T run(Supplier<T> work) {
        if (AfterCommit.active()) {
            // 이미 바깥 일괄 작업 안이다. 그 트랜잭션에 얹히고, 줄은 바깥이 비운다
            return tx.execute(status -> work.get());
        }
        AfterCommit.open();
        T result;
        try {
            result = tx.execute(status -> work.get());
        } catch (RuntimeException | Error e) {
            AfterCommit.discard();
            throw e;
        }
        AfterCommit.drain();
        return result;
    }

    public void run(Runnable work) {
        run(() -> {
            work.run();
            return null;
        });
    }
}
