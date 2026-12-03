package com.onionsoftware.mk119.commtestsuite.db.service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 일괄 작업을 거절한다. 아무것도 저장하지 않았고(트랜잭션 롤백), 문제 전부를 담는다.
 * 컨트롤러 공통 처리기(BatchRefusedAdvice)가 400 {error, problems} 로 돌려준다. docs/BULK_ATOMICITY_PLAN.md §3.2
 */
public class BatchRefusedException extends RuntimeException {
    private final List<String> problems;

    public BatchRefusedException(List<String> problems) {
        super("Nothing was saved. " + problems.size() + " problem(s).");
        this.problems = Collections.unmodifiableList(new ArrayList<>(problems));
    }

    public BatchRefusedException(String problem) {
        this(Collections.singletonList(problem));
    }

    public List<String> getProblems() {
        return problems;
    }

    /** 문제가 있으면 던진다 */
    public static void throwIfAny(List<String> problems) {
        if (problems != null && !problems.isEmpty()) throw new BatchRefusedException(problems);
    }
}
