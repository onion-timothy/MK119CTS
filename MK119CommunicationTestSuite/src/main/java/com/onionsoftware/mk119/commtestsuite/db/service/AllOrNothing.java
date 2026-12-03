package com.onionsoftware.mk119.commtestsuite.db.service;

import org.springframework.core.NestedExceptionUtils;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

import javax.persistence.EntityManager;
import javax.persistence.PersistenceContext;
import javax.persistence.PersistenceException;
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
    /** 몇 행마다 영속성 컨텍스트를 비울지. 수천 행을 한 트랜잭션에 넣어도 플러시 비용이 쌓이지 않게 한다 */
    static final int CHECKPOINT_ROWS = 200;

    private final TransactionTemplate tx;
    @PersistenceContext
    private EntityManager entityManager;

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
        } catch (DataAccessException | TransactionException | PersistenceException e) {
            // 검사 뒤에 끼어든 변경(이름 유일 등)이나 DB 가 거절한 값. 전부 되돌렸으므로 거절로 알린다
            AfterCommit.discard();
            // 드라이버 문구의 첫 줄만 쓴다. 뒤에는 SQL 문과 매개변수 값이 통째로 붙는다(MariaDB "Query is: …")
            String message = String.valueOf(NestedExceptionUtils.getMostSpecificCause(e).getMessage()).split("\\R", 2)[0];
            throw new BatchRefusedException("The database refused the change: " + message);
        } catch (RuntimeException | Error e) {
            AfterCommit.discard();
            throw e;
        }
        AfterCommit.drain();
        return result;
    }

    /**
     * 일괄 작업 안에서 n 번째 행을 넣은 뒤 부른다. {@link #CHECKPOINT_ROWS} 행마다 플러시하고 영속성 컨텍스트를 비운다.
     * 비운 뒤의 엔터티는 detached 다 — 그 뒤에는 id 로만 참조한다(ManyToOne 은 id 만 있으면 된다).
     */
    public void checkpoint(int n) {
        if (entityManager != null && n > 0 && n % CHECKPOINT_ROWS == 0) {
            entityManager.flush();
            entityManager.clear();
        }
    }

    public void run(Runnable work) {
        run(() -> {
            work.run();
            return null;
        });
    }
}
