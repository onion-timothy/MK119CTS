package com.onionsoftware.mk119.commtestsuite.web;

import com.onionsoftware.mk119.commtestsuite.db.service.BatchRefusedException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 거절된 일괄 작업 → 400 {@code {"error": "Nothing was saved. N problem(s).", "problems": [...]}}.
 * 화면은 js/cts-bulk.js 의 CtsBulk.failureText 로 보여 준다. docs/BULK_ATOMICITY_PLAN.md §3.2
 */
@RestControllerAdvice
public class BatchRefusedAdvice {

    @ExceptionHandler(BatchRefusedException.class)
    public ResponseEntity<Map<String, Object>> refused(BatchRefusedException e) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", e.getMessage());
        body.put("problems", e.getProblems());
        return ResponseEntity.badRequest().body(body);
    }
}
