package com.onionsoftware.mk119.commtestsuite.db.service;

import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;

/**
 * 런타임 반영(장비 기동·정지, 시뮬레이션·에러 스케줄, target 색인, OPC UA 게이트웨이 알림, Test Plan 스케줄 해제)을
 * {@link AllOrNothing} 의 트랜잭션이 커밋된 뒤로 미룬다. docs/BULK_ATOMICITY_PLAN.md §3.3
 * <ul>
 *   <li>AllOrNothing 밖(단건 저장 등)에서는 바로 실행한다 — 지금까지와 같다.</li>
 *   <li>AllOrNothing 안에서는 줄에 쌓았다가 커밋이 끝난 뒤 쌓인 순서대로 실행한다. 롤백되면 버린다.
 *       그래서 실패한 일괄 작업은 DB 도 런타임도 바꾸지 않는다.</li>
 * </ul>
 * 무엇을 멈출지 같은 "읽기"는 부른 그 자리(트랜잭션 안)에서 하고, 실제 동작만 이것으로 감싼다 —
 * 커밋 뒤에는 지운 행을 다시 읽을 수 없다.
 */
public final class AfterCommit {
    private static final ThreadLocal<List<Runnable>> QUEUE = new ThreadLocal<>();

    private AfterCommit() {
    }

    /** 줄이 열려 있으면 쌓고, 아니면 바로 실행한다 */
    public static void run(Runnable action) {
        List<Runnable> queue = QUEUE.get();
        if (queue == null) action.run();
        else queue.add(action);
    }

    static boolean active() {
        return QUEUE.get() != null;
    }

    static void open() {
        QUEUE.set(new ArrayList<>());
    }

    /** 커밋 뒤: 줄을 닫고 쌓인 것을 실행한다. 실행 중에 다시 부르면 바로 실행된다(줄이 닫혀 있으므로) */
    static void drain() {
        List<Runnable> queue = QUEUE.get();
        QUEUE.remove();
        if (queue == null) return;
        for (Runnable r : queue) {
            try {
                r.run();
            } catch (RuntimeException e) {
                // 커밋은 이미 끝났다. 런타임 실패(포트 바인딩 등)는 되돌리지 않고 남긴다 — 단건 저장과 같다
                LoggerFactory.getLogger("agent").error("A runtime step after saving failed.", e);
            }
        }
    }

    /** 롤백: 쌓인 것을 버린다 */
    static void discard() {
        QUEUE.remove();
    }
}
