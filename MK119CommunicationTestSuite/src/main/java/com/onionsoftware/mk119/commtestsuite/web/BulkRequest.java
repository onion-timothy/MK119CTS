package com.onionsoftware.mk119.commtestsuite.web;

import com.onionsoftware.mk119.commtestsuite.db.service.BatchRefusedException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 여러 건 삭제·켜기/끄기 요청의 본문. docs/BULK_ATOMICITY_PLAN.md §3.4
 * <ul>
 *   <li>삭제: {@code {"ids": [1, 2, 3]}}</li>
 *   <li>켜기/끄기: {@code {"items": [{"id": 1, "enabled": 0}, ...]}} — 화면이 바꿀 목표 값을 보낸다(Toggle 은 화면에서 계산)</li>
 * </ul>
 */
final class BulkRequest {
    private BulkRequest() {
    }

    /** "ids" 의 숫자들. 비어 있으면 emptyMessage 로 거절한다 */
    static List<Integer> ids(Map<String, Object> body, String emptyMessage) {
        List<Integer> out = new ArrayList<>();
        Object raw = body == null ? null : body.get("ids");
        if (raw instanceof List) {
            for (Object o : (List<?>) raw) if (o instanceof Number) out.add(((Number) o).intValue());
        }
        if (out.isEmpty()) throw new BatchRefusedException(emptyMessage);
        return out;
    }

    /** "items" 의 id → enabled(0·1). 값이 틀린 항목은 problems 에 "kind id: 문구" 로 적는다. 비어 있으면 emptyMessage 로 거절한다 */
    static Map<Integer, Integer> enabled(Map<String, Object> body, String kind, String emptyMessage, List<String> problems) {
        Map<Integer, Integer> out = new LinkedHashMap<>();
        Object raw = body == null ? null : body.get("items");
        if (raw instanceof List) {
            for (Object o : (List<?>) raw) {
                if (!(o instanceof Map)) continue;
                Object id = ((Map<?, ?>) o).get("id"), enabled = ((Map<?, ?>) o).get("enabled");
                if (!(id instanceof Number)) continue;
                int v = enabled instanceof Number ? ((Number) enabled).intValue() : -1;
                if (v != 0 && v != 1) problems.add(kind + " " + ((Number) id).intValue() + ": Enabled must be 0 or 1.");
                else out.put(((Number) id).intValue(), v);
            }
        }
        if (out.isEmpty() && problems.isEmpty()) throw new BatchRefusedException(emptyMessage);
        return out;
    }

    static Map<String, Object> result(String key, Object value) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put(key, value);
        return m;
    }
}
